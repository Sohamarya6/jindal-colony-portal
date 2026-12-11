package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import com.jindal.portal.api.RequestReview;
import com.jindal.portal.api.Scope;
import com.jindal.portal.security.Principal;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Accommodation shifting requests ({@code shift_request}). Uses the legacy common_constant
 * dictionary: 1 Pending By HOD, 2 Approved By HOD, 4 Rejected By HOD, 5 Final Approved,
 * 6 Reject By Admin, 8 Alloted.
 */
@WebServlet(name = "ShiftRequestServlet", urlPatterns = {"/api/shifting-requests", "/api/shifting-requests/*"})
public class ShiftRequestServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;
    private static final int PENDING_BY_HOD = 1, APPROVED_BY_HOD = 2, REJECTED_BY_HOD = 4, FINAL_APPROVED = 5, REJECTED_BY_ADMIN = 6;

    private static final String FROM = " FROM shift_request a" + Scope.userJoin("u", "a.emp_code")
            + " LEFT JOIN common_constant cc ON cc.common_constant_id = a.status"
            + " LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id WHERE a.isDeleted = 0";

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            String path = request.getPathInfo();
            if ("/form".equals(path)) return form(c, p);
            int id = pathId(request);
            if (id > 0) return detail(c, p, id);
            if (path == null || "/".equals(path)) return list(c, p, request);
            throw fail(404, "Unknown shifting-request endpoint.");
        });
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            int id = intParam(request, "id", 0);
            switch (param(request, "action")) {
                case "review": return RequestReview.apply(c, p, RequestReview.SHIFT, id, intParam(request, "status", 0));
                case "hod-approve": return RequestReview.apply(c, p, RequestReview.SHIFT, id, APPROVED_BY_HOD);
                case "hod-reject": return RequestReview.apply(c, p, RequestReview.SHIFT, id, REJECTED_BY_HOD);
                case "approve":
                case "final-approve": return RequestReview.apply(c, p, RequestReview.SHIFT, id, FINAL_APPROVED);
                case "reject":
                case "final-reject": return RequestReview.apply(c, p, RequestReview.SHIFT, id, REJECTED_BY_ADMIN);
                case "edit": return edit(c, p, request, id);
                case "":
                case "submit": return submit(c, p, request);
                default: throw fail(400, "Unsupported action.");
            }
        });
    }

    private Object list(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        Scope scope = Scope.resolve(p, param(request, "view"), "a", "hod_name", false);
        StringBuilder where = new StringBuilder(scope.sql);
        List<Object> params = new ArrayList<>(scope.params);
        List<Integer> statuses = statusList(request);
        if (!statuses.isEmpty()) {
            where.append(" AND a.status IN (").append(placeholders(statuses.size())).append(")");
            params.addAll(statuses);
        }
        String q = param(request, "q");
        if (!q.isEmpty()) {
            where.append(" AND (CAST(a.shift_req_pk_id AS CHAR) LIKE ? OR CONCAT('SFTREQ', a.shift_req_pk_id) LIKE ? OR a.emp_code LIKE ? OR ")
                 .append(Scope.nameExpr("u")).append(" LIKE ? OR a.quarter_no LIKE ? OR a.quarter_type LIKE ? OR a.reason_for_change LIKE ?)");
            for (int i = 0; i < 7; i++) params.add(like(q));
        }
        int total = count(c, "SELECT COUNT(*)" + FROM + where, params);
        String sort;
        switch (param(request, "sort")) {
            case "date": sort = dateExpr("a.shift_req_date"); break;
            case "employee": sort = "a.emp_code"; break;
            case "status": sort = "a.status"; break;
            default: sort = "a.shift_req_pk_id";
        }
        String dir = "asc".equals(param(request, "dir")) ? " ASC" : " DESC";
        int page = page(request), size = pageSize(request);
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add((page - 1) * size);
        List<Map<String, Object>> rows = rows(c, "SELECT a.shift_req_pk_id AS id, CONCAT('SFTREQ', a.shift_req_pk_id) AS requestCode, a.emp_code AS employeeCode, "
                + Scope.nameExpr("u") + " AS employeeName, COALESCE(NULLIF(a.quarter_no, ''), f.flat_name, a.current_addr) AS currentQuarter, "
                + "COALESCE(NULLIF(a.quarter_type, ''), a.types_of_quater) AS requestedType, a.shift_req_date AS requestDate, "
                + "a.status AS statusCode, cc.common_constant_name AS status, a.reason_for_change AS reason"
                + FROM + where + " ORDER BY " + sort + dir + ", a.shift_req_pk_id DESC LIMIT ? OFFSET ?", pageParams);
        boolean teamView = "team".equals(scope.view);
        for (Map<String, Object> r : rows) {
            int st = r.get("statusCode") == null ? 0 : ((Number) r.get("statusCode")).intValue();
            r.put("actions", RequestReview.actions(p, st, (String) r.get("employeeCode"), teamView));
            r.put("canEdit", canEdit(p, st, (String) r.get("employeeCode"), p.isAdmin() || teamView));
        }
        Map<String, Object> out = paged(rows, total, page, size, scope.view);
        out.put("views", Scope.views(p, false));
        return out;
    }

    private Object detail(Connection c, Principal p, int id) throws SQLException {
        Map<String, Object> row = null;
        for (String view : Scope.views(p, false)) {
            Scope scope = Scope.resolve(p, view, "a", "hod_name", false);
            List<Object> params = new ArrayList<>(scope.params);
            params.add(0, id);
            row = one(c, "SELECT a.shift_req_pk_id AS id, CONCAT('SFTREQ', a.shift_req_pk_id) AS requestCode, a.emp_code AS employeeCode, "
                    + Scope.nameExpr("u") + " AS employeeName, COALESCE(NULLIF(u.email, ''), NULLIF(a.shift_req_by, '')) AS email, u.department, u.designation, "
                    + "u.DOJ AS dateOfJoining, COALESCE(NULLIF(a.marital_status, ''), u.marital_status) AS maritalStatus, COALESCE(u.mobile, u.phone) AS contactNumber, "
                    + "a.no_of_children AS children, a.no_of_years AS yearsInQuarter, a.DOA AS dateOfAllotment, "
                    + "a.current_addr AS currentAddress, a.permanent_addr AS permanentAddress, COALESCE(NULLIF(a.quarter_no, ''), f.flat_name) AS currentQuarter, "
                    + "COALESCE(NULLIF(a.quarter_type, ''), a.types_of_quater) AS requestedType, a.nearBy_addr AS nearbyAddress, "
                    + "a.reason_for_change AS reason, a.reason AS additionalReason, a.shift_req_for AS requestFor, a.shift_req_date AS requestDate, "
                    + "a.status AS statusCode, cc.common_constant_name AS status, a.hod_name AS hodEmail, " + Scope.nameExpr("hu") + " AS hodName"
                    + " FROM shift_request a" + Scope.userJoin("u", "a.emp_code")
                    + " LEFT JOIN common_constant cc ON cc.common_constant_id = a.status"
                    + " LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id"
                    + " LEFT JOIN user hu ON hu.user_pk_id = (SELECT MAX(y.user_pk_id) FROM user y WHERE y.email = a.hod_name AND y.is_deleted = 0 AND a.hod_name <> '')"
                    + " WHERE a.shift_req_pk_id = ? AND a.isDeleted = 0" + scope.sql, params);
            if (row != null) { row.put("view", view); break; }
        }
        if (row == null) throw fail(404, "Request was not found or is outside your access scope.");
        int status = row.get("statusCode") == null ? 0 : ((Number) row.get("statusCode")).intValue();
        row.put("documents", DocumentServlet.list(c, "shift", id));
        boolean team = p.isHod() && inTeam(c, p, id);
        row.put("reviewActions", RequestReview.actions(p, status, (String) row.get("employeeCode"), team));
        row.put("canEdit", canEdit(p, status, (String) row.get("employeeCode"), p.isAdmin() || team));
        row.put("canAllot", p.isAdmin() && status == FINAL_APPROVED);
        return row;
    }

    private static boolean canEdit(Principal p, int status, String employeeCode, boolean inScope) {
        if (status != PENDING_BY_HOD || !inScope || !(p.isAdmin() || p.isHod())) return false;
        return employeeCode == null || !employeeCode.equalsIgnoreCase(p.employeeCode());
    }

    /** Edit of a Pending By HOD shifting request (HOD of the team or Super Admin): same fields and validation as the employee form. */
    private Object edit(Connection c, Principal p, HttpServletRequest request, int id) throws SQLException {
        if (id < 1) throw fail(400, "A valid request ID is required.");
        if (!p.isAdmin() && !p.isHod()) throw fail(403, "HOD Approver or Super Admin access is required to edit a request.");
        String requestedType = text(request, "requestedQuarterType", "Requested accommodation type", 255, true);
        String reason = text(request, "reason", "Reason for shifting", 255, true);
        String nearby = text(request, "nearbyAddress", "Nearby / preferred location", 255, false);
        Map<String, Object> row = one(c, "SELECT status, emp_code AS employeeCode FROM shift_request WHERE shift_req_pk_id = ? AND isDeleted = 0", id);
        if (row == null) throw fail(404, "Request was not found.");
        if (!p.isAdmin() && !inTeam(c, p, id)) throw fail(403, "This request is outside your HOD team.");
        String code = String.valueOf(row.get("employeeCode"));
        if (code.equalsIgnoreCase(p.employeeCode())) throw fail(403, "You cannot edit your own request here.");
        int current = row.get("status") == null ? 0 : ((Number) row.get("status")).intValue();
        if (current != PENDING_BY_HOD) throw fail(409, "SFTREQ" + id + " can be edited only while it is Pending By HOD.");
        if (count(c, "SELECT COUNT(*) FROM shift_request WHERE isDeleted = 0 AND emp_code = ? AND shift_req_pk_id <> ? AND status IN (1, 2, 5)", code, id) > 0) {
            throw fail(409, "Employee " + code + " already has another shifting request that is under review or awaiting allotment.");
        }
        if (update(c, "UPDATE shift_request SET quarter_type = ?, types_of_quater = ?, reason_for_change = ?, nearBy_addr = ? WHERE shift_req_pk_id = ? AND isDeleted = 0 AND status = ?",
                requestedType, requestedType, reason, nearby, id, PENDING_BY_HOD) != 1) {
            throw fail(409, "SFTREQ" + id + " was changed by someone else. Reload and try again.");
        }
        return map("success", true, "id", id, "requestCode", "SFTREQ" + id);
    }

    private Object form(Connection c, Principal p) throws SQLException {
        if (!p.isEmployee()) throw fail(403, "ROLE_USER is required to submit a shifting request.");
        if (!com.jindal.portal.api.QuarterAccess.allowed(c, p.employeeCode())) throw fail(403, "Shift requests are open only to the employees on the quarter list.");
        Profile profile = profile(c, p.employeeCode());
        if (profile == null) throw fail(404, "Employee profile was not found.");
        return map("employeeCode", p.employeeCode(), "name", profile.name, "email", profile.email, "designation", profile.designation,
                "department", profile.department, "maritalStatus", profile.maritalStatus, "hodEmail", profile.hodEmail, "currentQuarter", profile.currentQuarter);
    }

    private Object submit(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        if (!p.isEmployee()) throw fail(403, "ROLE_USER is required to submit a shifting request.");
        if (!com.jindal.portal.api.QuarterAccess.allowed(c, p.employeeCode())) throw fail(403, "Shift requests are open only to the employees on the quarter list.");
        String requestedType = text(request, "requestedQuarterType", "Requested accommodation type", 255, true);
        String reason = text(request, "reason", "Reason for shifting", 255, true);
        String nearby = text(request, "nearbyAddress", "Nearby / preferred location", 255, false);
        Profile profile = profile(c, p.employeeCode());
        if (profile == null) throw fail(403, "Your employee profile is unavailable for a shifting request.");
        // Original portal (header.jsp) offered shifting only to employees holding a quarter (request status 8/10).
        if (profile.flatId == null) throw fail(409, "A shifting request needs a current quarter allotment. You have no active allotment.");
        if (count(c, "SELECT COUNT(*) FROM shift_request WHERE isDeleted = 0 AND emp_code = ? AND status IN (1, 2, 5)", p.employeeCode()) > 0) {
            throw fail(409, "You already have a shifting request that is under review or awaiting allotment.");
        }
        int id = insert(c, "INSERT INTO shift_request (current_addr,emp_code,hod_name,isDeleted,marital_status,nearBy_addr,quarter_no,quarter_type,reason_for_change,"
                + "shift_req_by,shift_req_date,status,flat_fk_id,types_of_quater) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                profile.currentQuarter, p.employeeCode(), profile.hodEmail, 0, profile.maritalStatus, nearby, profile.currentQuarter, requestedType, reason,
                profile.loginId, today(), PENDING_BY_HOD, profile.flatId, requestedType);
        return map("success", true, "id", id, "requestCode", "SFTREQ" + id, "status", "Pending By HOD");
    }

    private static boolean inTeam(Connection c, Principal p, int id) throws SQLException {
        Scope team = Scope.resolve(p, "team", "a", "hod_name", false);
        List<Object> params = new ArrayList<>(team.params);
        params.add(0, id);
        return count(c, "SELECT COUNT(*) FROM shift_request a WHERE a.shift_req_pk_id = ? AND a.isDeleted = 0" + team.sql, params) == 1;
    }

    private static final class Profile { String name, email, loginId, designation, department, hodEmail, maritalStatus, currentQuarter; Integer flatId; }

    private static Profile profile(Connection c, String employeeCode) throws SQLException {
        Map<String, Object> u = one(c, "SELECT " + Scope.nameExpr("u") + " AS name, u.email, u.user_id, u.designation, u.department, u.hod_emailId, u.marital_status "
                + "FROM user u WHERE u.emp_code = ? AND u.is_deleted = 0 ORDER BY u.user_pk_id DESC LIMIT 1", employeeCode);
        if (u == null) return null;
        Profile p = new Profile();
        p.name = (String) u.get("name"); p.email = (String) u.get("email"); p.designation = (String) u.get("designation");
        // Original shift_req_by = the employee's login id (user.user_id): 49 of 52 live rows.
        p.loginId = u.get("user_id") == null || String.valueOf(u.get("user_id")).isEmpty() ? p.email : (String) u.get("user_id");
        p.department = (String) u.get("department"); p.hodEmail = (String) u.get("hod_emailId"); p.maritalStatus = (String) u.get("marital_status");
        Map<String, Object> allotment = one(c, "SELECT a.flat_fk_id, f.flat_name FROM accommodation_allotment a LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id AND f.isDeleted = 0 "
                + "WHERE a.emp_code = ? AND COALESCE(a.is_deleted, 0) = 0 AND COALESCE(a.is_allocated, 0) = 0 ORDER BY a.allotment_pk_id DESC LIMIT 1", employeeCode);
        if (allotment != null) { p.flatId = (Integer) allotment.get("flat_fk_id"); p.currentQuarter = (String) allotment.get("flat_name"); }
        if (p.currentQuarter == null) p.currentQuarter = "";
        return p;
    }
}
