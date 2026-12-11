package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import com.jindal.portal.api.Scope;
import com.jindal.portal.security.PortalRole;
import com.jindal.portal.security.Principal;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import com.jindal.portal.api.UserOps;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Employee directory ({@code user}, {@code user_roles}, {@code role}).
 * Super Admin: full directory, email maintenance and role assignment.
 * HOD Approver: read-only list of employees whose profile names the HOD's email.
 * Everyone: own profile via /me.
 */
@WebServlet(name = "UserServlet", urlPatterns = {"/api/users", "/api/users/*"})
public class UserServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;
    private static final String ROLES = "(SELECT GROUP_CONCAT(DISTINCT r.role_name ORDER BY r.role_pk_id SEPARATOR ',') FROM user_roles ur "
            + "JOIN role r ON r.role_pk_id = CAST(ur.role_fk_id AS UNSIGNED) WHERE ur.user_fk_id = CAST(u.user_pk_id AS CHAR))";

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            String path = request.getPathInfo();
            if ("/me".equals(path)) return profile(c, p, p.userId(), true);
            if ("/detail".equals(path)) {
                int userId = intParam(request, "id", 0);
                if (!p.isAdmin() && !(p.isHod() && inTeam(c, p, userId)) && userId != p.userId()) throw fail(403, "You are not authorized to view this employee.");
                return profile(c, p, userId, false);
            }
            if ("/edit-data".equals(path)) {
                if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
                return editData(c, intParam(request, "id", 0));
            }
            if (path == null || "/".equals(path)) return list(c, p, request);
            throw fail(404, "Unknown user endpoint.");
        });
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
            int userId = intParam(request, "id", 0);
            if (userId < 1 || count(c, "SELECT COUNT(*) FROM user WHERE user_pk_id = ? AND is_deleted = 0", userId) != 1) throw fail(404, "Employee was not found.");
            switch (param(request, "action")) {
                case "update-email": {
                    String email = text(request, "email", "Email", 255, true);
                    if (!email.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")) throw fail(400, "Enter a valid email address.");
                    if (update(c, "UPDATE user SET email = ?, modify_by = ?, modify_date = NOW() WHERE user_pk_id = ? AND is_deleted = 0", email, p.employeeCode(), userId) != 1) {
                        throw fail(404, "Employee was not found.");
                    }
                    return map("success", true, "email", email);
                }
                case "edit": return edit(c, p, request, userId);
                case "assign-role":
                case "revoke-role": {
                    PortalRole role;
                    try { role = PortalRole.valueOf(param(request, "role")); } catch (IllegalArgumentException e) { throw fail(400, "Select a valid role."); }
                    boolean assign = "assign-role".equals(param(request, "action"));
                    if (!assign && userId == p.userId() && role == PortalRole.USER_ADMIN) throw fail(409, "You cannot revoke your own Super Admin role.");
                    int changed = assign
                            ? update(c, "INSERT INTO user_roles (role_fk_id, user_fk_id) SELECT CAST(r.role_pk_id AS CHAR), CAST(? AS CHAR) FROM role r WHERE r.role_name = ? "
                                + "AND NOT EXISTS (SELECT 1 FROM user_roles ur WHERE ur.role_fk_id = CAST(r.role_pk_id AS CHAR) AND ur.user_fk_id = CAST(? AS CHAR))",
                                userId, role.databaseName(), userId)
                            : update(c, "DELETE ur FROM user_roles ur JOIN role r ON ur.role_fk_id = CAST(r.role_pk_id AS CHAR) WHERE ur.user_fk_id = CAST(? AS CHAR) AND r.role_name = ?",
                                userId, role.databaseName());
                    if (changed == 0) throw fail(409, assign ? "The employee already has this role." : "The employee does not have this role.");
                    return map("success", true);
                }
                default: throw fail(400, "Unsupported action.");
            }
        });
    }

    private static final String[][] EDIT_KEYS = {{"firstName", "first_name"}, {"lastName", "last_name"}, {"email", "email"}, {"mobile", "mobile"}, {"phone", "phone"},
        {"extension", "ext_no"}, {"designation", "designation"}, {"department", "department"}, {"dateOfJoining", "date_of_joining"}, {"dateOfGrade", "date_of_grade"},
        {"gender", "gender"}, {"maritalStatus", "marital_status"}, {"hodLoginId", "hod_login_id"}, {"companyId", "company_id"}, {"companyName", "company_name"}, {"locationId", "location_id"}};

    /**
     * Super Admin full edit: names, email, contacts, designation / department (master list), dates, gender, marital status,
     * HOD login id, portal status and roles. Only the fields that are sent are changed. {@code emp_code} and the login id
     * ({@code user_id}) are never written, and neither is the password. One transaction.
     */
    private Object edit(Connection c, Principal p, HttpServletRequest request, int userId) throws SQLException {
        Map<String, String> in = new HashMap<>();
        for (String[] k : EDIT_KEYS) if (request.getParameter(k[0]) != null) in.put(k[1], param(request, k[0]));
        if (request.getParameter("name") != null && !in.containsKey("first_name")) {   // older callers send one "name"
            String name = param(request, "name");
            int space = name.indexOf(' ');
            in.put("first_name", space > 0 ? name.substring(0, space) : name);
            in.put("last_name", space > 0 ? name.substring(space + 1).trim() : "");
        }
        Integer status = null;
        if (request.getParameter("userStatus") != null) {
            String statusText = param(request, "userStatus");
            if (!statusText.matches("[01]")) throw fail(400, "Status must be Active or Deactivated.");
            status = Integer.parseInt(statusText);
            if (status == 1 && userId == p.userId()) throw fail(409, "You cannot deactivate your own account.");
        }
        Set<PortalRole> wanted = null;
        if (request.getParameter("roles") != null) {
            wanted = EnumSet.noneOf(PortalRole.class);
            for (String r : param(request, "roles").split(",")) {
                if (r.trim().isEmpty()) continue;
                try { wanted.add(PortalRole.valueOf(r.trim())); } catch (IllegalArgumentException e) { throw fail(400, "Select valid roles."); }
            }
            if (wanted.isEmpty()) throw fail(400, "An employee needs at least one portal role.");
            if (userId == p.userId() && !wanted.contains(PortalRole.USER_ADMIN)) throw fail(409, "You cannot revoke your own Super Admin role.");
        }
        Map<String, Object> cur = one(c, "SELECT " + UserOps.CURRENT_COLS + " FROM user u WHERE u.user_pk_id = ? AND u.is_deleted = 0", userId);
        if (cur == null) throw fail(404, "Employee was not found.");
        Map<String, Object> cols = UserOps.clean(c, in, cur, true);
        Object hod = cols.get("hod_emailId");
        if (hod != null && String.valueOf(hod).equalsIgnoreCase(String.valueOf(cur.get("login_id")))) throw fail(400, "An employee cannot be their own HOD.");
        c.setAutoCommit(false);
        try {
            UserOps.applyUpdate(c, userId, cols, p.employeeCode(), status);
            if (wanted != null) UserOps.syncRoles(c, userId, wanted);
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
        Map<String, Object> out = one(c, "SELECT u.name AS name, u.designation AS designation, u.department AS department, u.mobile AS mobile, u.hod_emailId AS hodLoginId, u.hod_name AS hodName, u.user_status AS userStatus, " + ROLES + " AS roles FROM user u WHERE u.user_pk_id = ?", userId);
        out.put("success", true);
        return out;
    }

    /** Values for the edit form (Super Admin): stored values in CSV-column naming plus roles. */
    private Object editData(Connection c, int userId) throws SQLException {
        Map<String, Object> row = one(c, "SELECT " + UserOps.CURRENT_COLS + ", " + ROLES + " AS roles FROM user u WHERE u.user_pk_id = ? AND u.is_deleted = 0", userId);
        if (row == null) throw fail(404, "Employee was not found.");
        return row;
    }

    private Object list(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        List<String> views = new ArrayList<>();
        if (p.isAdmin()) views.add("all");
        if (p.isHod()) views.add("team");
        if (views.isEmpty()) throw fail(403, "Your role cannot browse the employee directory.");
        String view = views.contains(param(request, "view")) ? param(request, "view") : views.get(0);
        StringBuilder where = new StringBuilder(" FROM user u WHERE u.is_deleted = 0");
        List<Object> params = new ArrayList<>();
        if ("team".equals(view)) { where.append(" AND u.hod_emailId = ?"); params.add(p.hodKey()); }
        String status = param(request, "userStatus");
        if (status.matches("\\d")) { where.append(" AND u.user_status = ?"); params.add(Integer.parseInt(status)); }
        String role = param(request, "role");
        if (!role.isEmpty()) {
            PortalRole r;
            try { r = PortalRole.valueOf(role); } catch (IllegalArgumentException e) { throw fail(400, "Unknown role filter."); }
            where.append(" AND EXISTS (SELECT 1 FROM user_roles ur JOIN role rr ON rr.role_pk_id = CAST(ur.role_fk_id AS UNSIGNED) WHERE ur.user_fk_id = CAST(u.user_pk_id AS CHAR) AND rr.role_name = ?)");
            params.add(r.databaseName());
        }
        String q = param(request, "q");
        if (!q.isEmpty()) {
            where.append(" AND (u.emp_code LIKE ? OR ").append(Scope.nameExpr("u")).append(" LIKE ? OR u.email LIKE ? OR u.department LIKE ? OR u.designation LIKE ?)");
            for (int i = 0; i < 5; i++) params.add(like(q));
        }
        int total = count(c, "SELECT COUNT(*)" + where, params);
        String sort;
        switch (param(request, "sort")) {
            case "code": sort = "u.emp_code"; break;
            case "name": sort = Scope.nameExpr("u"); break;
            case "department": sort = "u.department"; break;
            case "designation": sort = "u.designation"; break;
            default: sort = "u.user_pk_id";
        }
        String dir = "asc".equals(param(request, "dir")) ? " ASC" : " DESC";
        int page = page(request), size = pageSize(request);
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add((page - 1) * size);
        List<Map<String, Object>> rows = rows(c, "SELECT u.user_pk_id AS id, u.emp_code AS employeeCode, " + Scope.nameExpr("u") + " AS name, u.email, u.department, "
                + "u.designation, u.user_status AS userStatus, " + ROLES + " AS roles" + where + " ORDER BY " + sort + dir + ", u.user_pk_id DESC LIMIT ? OFFSET ?", pageParams);
        Map<String, Object> out = paged(rows, total, page, size, view);
        out.put("views", views);
        out.put("canManage", p.isAdmin());
        return out;
    }

    private static boolean inTeam(Connection c, Principal p, int userId) throws SQLException {
        return count(c, "SELECT COUNT(*) FROM user WHERE user_pk_id = ? AND is_deleted = 0 AND hod_emailId = ?", userId, p.hodKey()) == 1;
    }

    private Object profile(Connection c, Principal p, int userId, boolean self) throws SQLException {
        Map<String, Object> row = one(c, "SELECT u.user_pk_id AS id, u.emp_code AS employeeCode, " + Scope.nameExpr("u") + " AS name, u.email, u.department, u.designation, "
                + "u.DOJ AS dateOfJoining, u.gender, u.marital_status AS maritalStatus, COALESCE(u.mobile, u.phone) AS mobile, u.ext_no AS extension, "
                + "u.hod_name AS hodName, u.hod_emailId AS hodEmail, u.user_status AS userStatus, " + ROLES + " AS roles "
                + "FROM user u WHERE u.user_pk_id = ? AND u.is_deleted = 0", userId);
        if (row == null) throw fail(404, "Employee profile was not found.");
        String code = (String) row.get("employeeCode");
        row.put("allotment", one(c, "SELECT a.booking_date AS bookingDate, f.flat_name AS flat, t.tower_name AS tower, fl.floor_name AS floor, sa.sub_accommodation_name AS subAccommodation "
                + "FROM accommodation_allotment a LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id LEFT JOIN tower t ON t.tower_pk_id = a.tower_fk_id "
                + "LEFT JOIN floor fl ON fl.floor_pk_id = a.floo_fk_id LEFT JOIN sub_accommodation sa ON sa.sub_accommodation_pk_id = a.sub_accommodation_fk_id "
                + "WHERE a.emp_code = ? AND COALESCE(a.is_deleted, 0) = 0 AND COALESCE(a.is_allocated, 0) = 0 ORDER BY a.allotment_pk_id DESC LIMIT 1", code));
        row.put("requestCounts", map(
                "accommodation", count(c, "SELECT COUNT(*) FROM accom_request WHERE isDeleted = 0 AND emp_code = ?", code),
                "complaints", count(c, "SELECT COUNT(*) FROM complaint WHERE isDeleted = 0 AND emp_code = ?", code),
                "shifting", count(c, "SELECT COUNT(*) FROM shift_request WHERE isDeleted = 0 AND emp_code = ?", code)));
        row.put("canManage", p.isAdmin());
        row.put("self", self || userId == p.userId());
        return row;
    }
}
