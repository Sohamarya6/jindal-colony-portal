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
 * Accommodation requests ({@code accom_request}). Status codes come from {@code common_constant}:
 * 1 Pending By HOD, 2 Approved By HOD, 4 Rejected By HOD, 5 Final Approved, 6 Reject By Admin,
 * 8 Alloted, 11 Permanent Vacant.
 */
@WebServlet(name = "AccommodationRequestServlet", urlPatterns = {"/api/accommodation-requests", "/api/accommodation-requests/*"})
public class AccommodationRequestServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;
    static final int PENDING_BY_HOD = 1, APPROVED_BY_HOD = 2, REJECTED_BY_HOD = 4, FINAL_APPROVED = 5, REJECT_BY_ADMIN = 6;
    /**
     * Statuses that keep an employee from raising another accommodation request: under review (1, 2), awaiting
     * allotment (5), allotted (8) or temporarily vacated (10). The original portal (header.jsp) blocked any
     * request other than 11 Permanent Vacant; rejected requests (4, 6) may be followed by a new one, as the
     * modernization brief requires only open requests to be blocked.
     */
    static final String BLOCKING_STATUSES = "1, 2, 5, 8";   // 10 (Temporary Vacant) no longer blocks: someone who gave the flat up can ask again

    static final String FROM = " FROM accom_request a" + Scope.userJoin("u", "a.emp_code")
            + " LEFT JOIN common_constant cc ON cc.common_constant_id = a.status"
            + " LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id"
            + " LEFT JOIN designation dg ON dg.desg_pk_id = a.designation_fk_id"
            + " WHERE a.isDeleted = 0";

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            String path = request.getPathInfo();
            if ("/form".equals(path)) return form(c, p, request);
            int id = pathId(request);
            if (id > 0) return detail(c, p, id, param(request, "view"));
            if (path == null || "/".equals(path)) return list(c, p, request);
            throw fail(404, "Unknown accommodation-request endpoint.");
        });
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            String action = param(request, "action");
            int id = intParam(request, "id", 0);
            switch (action) {
                // The four original review actions (status written = option value in the original dropdown).
                case "review": return RequestReview.apply(c, p, RequestReview.ACCOMMODATION, id, intParam(request, "status", 0));
                // Earlier action names kept as aliases of the same rules.
                case "hod-approve": return RequestReview.apply(c, p, RequestReview.ACCOMMODATION, id, APPROVED_BY_HOD);
                case "hod-reject": return RequestReview.apply(c, p, RequestReview.ACCOMMODATION, id, REJECTED_BY_HOD);
                case "final-approve": return RequestReview.apply(c, p, RequestReview.ACCOMMODATION, id, FINAL_APPROVED);
                case "final-reject": return RequestReview.apply(c, p, RequestReview.ACCOMMODATION, id, REJECT_BY_ADMIN);
                case "submit-for": return submitFor(c, p, request);
                case "edit": return edit(c, p, request);
                case "decide": return decide(c, p, request, id);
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
            where.append(" AND (CAST(a.accom_req_pk_id AS CHAR) LIKE ? OR CONCAT('REQ', a.accom_req_pk_id) LIKE ? OR a.emp_code LIKE ? OR a.req_by LIKE ? OR ")
                 .append(Scope.nameExpr("u")).append(" LIKE ? OR f.flat_name LIKE ? OR a.reason LIKE ?)");
            String like = like(q);
            for (int i = 0; i < 7; i++) params.add(like);
        }
        int total = count(c, "SELECT COUNT(*)" + FROM + where, params);
        String sort;
        switch (param(request, "sort")) {
            case "date": sort = dateExpr("a.req_date"); break;
            case "employee": sort = "a.emp_code"; break;
            case "status": sort = "a.status"; break;
            default: sort = "a.accom_req_pk_id";
        }
        String dir = "asc".equals(param(request, "dir")) ? " ASC" : " DESC";
        int page = page(request), size = pageSize(request);
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add((page - 1) * size);
        List<Map<String, Object>> rows = rows(c, "SELECT a.accom_req_pk_id AS id, CONCAT('REQ', a.accom_req_pk_id) AS requestCode, a.emp_code AS employeeCode, "
                + Scope.nameExpr("u") + " AS employeeName, COALESCE(NULLIF(u.email, ''), NULLIF(a.req_by, '')) AS email, a.req_date AS requestDate, "
                + "f.flat_name AS flat, a.status AS statusCode, cc.common_constant_name AS status, a.reason AS reason, "
                + "COALESCE(NULLIF(a.designation_name, ''), dg.desg_name, u.designation) AS designation, a.hod_name AS hodEmail"
                + FROM + where + " ORDER BY " + sort + dir + ", a.accom_req_pk_id DESC LIMIT ? OFFSET ?", pageParams);
        boolean teamView = "team".equals(scope.view);
        for (Map<String, Object> r : rows) {
            int st = r.get("statusCode") == null ? 0 : ((Number) r.get("statusCode")).intValue();
            r.put("actions", RequestReview.actions(p, st, (String) r.get("employeeCode"), teamView));
            r.put("canEdit", canEdit(p, st, (String) r.get("employeeCode"), p.isAdmin() || teamView));
        }
        Map<String, Object> out = paged(rows, total, page, size, scope.view);
        out.put("views", Scope.views(p, false));
        out.put("canRaiseForEmployee", p.isAdmin());
        return out;
    }

    private Object detail(Connection c, Principal p, int id, String requestedView) throws SQLException {
        Map<String, Object> row = null;
        String matchedView = null;
        // A record is visible when ANY of the principal's views contains it.
        for (String view : Scope.views(p, false)) {
            Scope scope = Scope.resolve(p, view, "a", "hod_name", false);
            List<Object> params = new ArrayList<>(scope.params);
            params.add(0, id);
            row = one(c, "SELECT a.accom_req_pk_id AS id, CONCAT('REQ', a.accom_req_pk_id) AS requestCode, a.emp_code AS employeeCode, "
                    + "COALESCE(" + Scope.nameExpr("u") + ", NULLIF(a.first_name, '')) AS employeeName, "
                    + "COALESCE(NULLIF(u.email, ''), NULLIF(a.req_by, '')) AS email, a.req_by AS requestedBy, "
                    + "COALESCE(NULLIF(a.department_name, ''), dp.dept_name, u.department) AS department, "
                    + "COALESCE(NULLIF(a.designation_name, ''), dg.desg_name, u.designation) AS designation, "
                    + "COALESCE(NULLIF(a.DOJ, ''), u.DOJ) AS dateOfJoining, COALESCE(NULLIF(a.marital_status, ''), u.marital_status) AS maritalStatus, "
                    + "COALESCE(NULLIF(a.mobile, ''), u.mobile, u.phone) AS contactNumber, a.no_of_children AS children, "
                    + "a.req_date AS requestDate, a.status AS statusCode, cc.common_constant_name AS status, "
                    + "a.types_of_quater AS requestedType, a.req_for AS requestFor, a.employee_join AS joiningType, "
                    + "a.reason AS reason, a.reasonFor_accom AS reasonDetail, a.current_addr AS currentAddress, a.permanent_addr AS permanentAddress, "
                    + "a.nearBy_addr AS nearbyAddress, COALESCE(lt.location_name, lr.location_name) AS location, f.flat_name AS allottedFlat, "
                    + "a.hod_name AS hodEmail, " + Scope.nameExpr("hu") + " AS hodName, a.req_doc_path AS legacyDocumentPath"
                    + " FROM accom_request a" + Scope.userJoin("u", "a.emp_code")
                    + " LEFT JOIN common_constant cc ON cc.common_constant_id = a.status"
                    + " LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id"
                    + " LEFT JOIN designation dg ON dg.desg_pk_id = a.designation_fk_id"
                    + " LEFT JOIN department dp ON dp.dept_pk_id = a.department_fk_id"
                    + " LEFT JOIN location lt ON lt.location_pk_id = NULLIF(a.location_transfer_fk_id, '')"
                    + " LEFT JOIN location lr ON lr.location_pk_id = NULLIF(a.req_loc, '')"
                    + " LEFT JOIN user hu ON hu.user_pk_id = (SELECT MAX(y.user_pk_id) FROM user y WHERE y.email = a.hod_name AND y.is_deleted = 0 AND a.hod_name <> '')"
                    + " WHERE a.accom_req_pk_id = ? AND a.isDeleted = 0" + scope.sql, params);
            if (row != null) { matchedView = view; break; }
        }
        if (row == null) throw fail(404, "Request was not found or is outside your access scope.");
        int status = row.get("statusCode") == null ? 0 : ((Number) row.get("statusCode")).intValue();
        row.put("view", matchedView);
        row.put("documents", DocumentServlet.list(c, "accommodation", id));
        boolean team = p.isHod() && inTeam(c, p, id);
        row.put("reviewActions", RequestReview.actions(p, status, (String) row.get("employeeCode"), team));
        row.put("canEdit", canEdit(p, status, (String) row.get("employeeCode"), p.isAdmin() || team));
        row.put("canAllot", p.isAdmin() && status == FINAL_APPROVED);
        row.put("allotment", allotmentOf(c, id));
        return row;
    }

    /** Edit is offered on Pending By HOD requests to the Super Admin and to the HOD of the team, never on one's own request. */
    private static boolean canEdit(Principal p, int status, String employeeCode, boolean inScope) {
        if (status != PENDING_BY_HOD || !inScope || !(p.isAdmin() || p.isHod())) return false;
        return employeeCode == null || !employeeCode.equalsIgnoreCase(p.employeeCode());
    }

    /**
     * The quarter booked for a request: the request's {@code flat_fk_id} (written by the Book action) joined to the employee's
     * allotment row for that flat. Callers have already proven the principal may see the request.
     */
    private static Map<String, Object> allotmentOf(Connection c, int id) throws SQLException {
        return one(c, "SELECT f.flat_name AS flat, t.tower_name AS tower, fl.floor_name AS floor, sa.sub_accommodation_name AS subAccommodation, "
                + "al.booking_date AS bookingDate, al.vacant_date AS vacantDate, "
                + "CASE WHEN COALESCE(al.is_allocated, 0) = 0 THEN 'Current allotment' ELSE 'Vacated' END AS allotmentStatus, cc.common_constant_name AS requestStatus "
                + "FROM accom_request a JOIN flat f ON f.flat_pk_id = CAST(NULLIF(a.flat_fk_id, '') AS UNSIGNED) "
                + "LEFT JOIN accommodation_allotment al ON al.allotment_pk_id = (SELECT MAX(x.allotment_pk_id) FROM accommodation_allotment x WHERE x.flat_fk_id = f.flat_pk_id "
                + "AND x.emp_code = a.emp_code AND COALESCE(x.is_deleted, 0) = 0) "
                + "LEFT JOIN tower t ON t.tower_pk_id = al.tower_fk_id LEFT JOIN floor fl ON fl.floor_pk_id = al.floo_fk_id "
                + "LEFT JOIN sub_accommodation sa ON sa.sub_accommodation_pk_id = al.sub_accommodation_fk_id "
                + "LEFT JOIN common_constant cc ON cc.common_constant_id = a.status WHERE a.accom_req_pk_id = ? AND a.isDeleted = 0", id);
    }

    /** Profile of the newest live user row for an employee code (the source of every profile column of a request). */
    private static Map<String, Object> employee(Connection c, String employeeCode) throws SQLException {
        return one(c, "SELECT u.user_pk_id AS userId, u.emp_code AS employeeCode, " + Scope.nameExpr("u") + " AS name, u.email, u.user_id AS loginId, "
                + "u.department, u.designation, u.department_fk_id AS departmentId, u.designation_fk_id AS designationId, u.DOJ AS dateOfJoining, "
                + "u.marital_status AS maritalStatus, COALESCE(u.mobile, u.phone) AS mobile, u.hod_emailId AS hodEmail, u.hod_name AS hodName "
                + "FROM user u WHERE u.user_pk_id = (SELECT MAX(x.user_pk_id) FROM user x WHERE x.emp_code = ? AND x.is_deleted = 0)", employeeCode);
    }

    private static Map<String, Object> openRequest(Connection c, String employeeCode) throws SQLException {
        return one(c, "SELECT a.accom_req_pk_id AS id, a.status AS statusCode, cc.common_constant_name AS status FROM accom_request a "
                + "LEFT JOIN common_constant cc ON cc.common_constant_id = a.status WHERE a.isDeleted = 0 AND a.emp_code = ? AND a.status IN (" + BLOCKING_STATUSES + ") "
                + "ORDER BY a.accom_req_pk_id DESC LIMIT 1", employeeCode);
    }

    /**
     * GET /form: the signed-in employee's own profile, or, for the Super Admin with {@code ?employee=CODE}, the
     * profile of the employee the request is being raised for.
     */
    private Object form(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        String target = param(request, "employee");
        String code;
        if (!target.isEmpty()) {
            if (!p.isAdmin()) throw fail(403, "Only the Super Admin can raise a request for another employee.");
            if (target.length() > 255) throw fail(400, "Employee code is too long.");
            code = target;
        } else {
            if (!p.isEmployee()) throw fail(403, "ROLE_USER is required to submit an accommodation request.");
        if (!com.jindal.portal.api.QuarterAccess.allowed(c, p.employeeCode())) throw fail(403, "Quarter requests are open only to the employees on the quarter list.");
            if (com.jindal.portal.api.Allotments.active(c, p.employeeCode())) throw fail(403, "Quarter requests are not available while you hold an allotted quarter.");
            code = p.employeeCode();
        }
        Map<String, Object> profile = employee(c, code);
        if (profile == null) throw fail(404, "Employee " + code + " was not found.");
        profile.remove("loginId");
        profile.remove("userId");
        profile.remove("departmentId");
        profile.remove("designationId");
        profile.put("openRequest", openRequest(c, (String) profile.get("employeeCode")));
        return profile;
    }

    /**
     * HOD queue decision: Approve = "Approved By HOD" (2), Reject = "Rejected By HOD" (4, reason required). Only a request that is
     * still Pending By HOD (1) can be decided: 409 otherwise, 403 for a HOD outside the team (see RequestReview.apply).
     */
    private Object decide(Connection c, Principal p, HttpServletRequest request, int id) throws SQLException {
        String decision = param(request, "decision");
        if (!"approve".equals(decision) && !"reject".equals(decision)) throw fail(400, "Decision must be approve or reject.");
        return com.jindal.portal.api.HodDecision.decide(c, p, id, "approve".equals(decision), param(request, "reason"));
    }
    private Object submit(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        if (!p.isEmployee()) throw fail(403, "ROLE_USER is required to submit an accommodation request.");
        if (!com.jindal.portal.api.QuarterAccess.allowed(c, p.employeeCode())) throw fail(403, "Quarter requests are open only to the employees on the quarter list.");
        if (com.jindal.portal.api.Allotments.active(c, p.employeeCode())) throw fail(403, "Quarter requests are not available while you hold an allotted quarter.");
        return create(c, p.employeeCode(), request, true);
    }

    /**
     * Super Admin raises a request on behalf of an employee. The original application has no such screen (its request
     * forms always used the signed-in user, {@code newUser}); the stored row is therefore identical to one the employee
     * submits: identity, profile and HOD come from the employee's own user row, never from the form.
     */
    private Object submitFor(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        if (!p.isAdmin()) throw fail(403, "Only the Super Admin can raise a request for another employee.");
        String code = text(request, "employeeCode", "Employee", 255, true);
        return create(c, code, request, false);
    }

    /**
     * Inserts a request with the values of the original form (request-detail.jsp &rarr; req-accom.jisl &rarr;
     * AccomRequestServiceImpl.accomRequest): status 1, req_date today, {@code req_by} = employee's login id
     * ({@code user.user_id}, the original's {@code newUser.username}; email when it is empty), {@code emp_code} and
     * {@code hod_name} (= {@code user.hod_emailId}) from the employee's user row, {@code user_fk_id} and
     * {@code first_name} left NULL as in the original rows.
     */
    /** The editable fields of the request form, validated once for both create and edit. */
    private static final class Form {
        String reason, currentAddress, permanentAddress, marital, mobile, joining, quarterType, nearby, department, designation;   // department / designation: typed only when the profile has none
        Integer children;

        static Form parse(HttpServletRequest request) {
            Form f = new Form();
            f.reason = text(request, "reason", "Reason for request", 255, true);
            f.currentAddress = text(request, "currentAddress", "Current address", 255, true);
            f.permanentAddress = text(request, "permanentAddress", "Permanent address", 255, true);
            f.marital = text(request, "maritalStatus", "Marital status", 255, true);
            f.mobile = text(request, "mobile", "Contact number", 255, false);
            f.joining = text(request, "employeeJoin", "Joining type", 255, false);
            f.quarterType = text(request, "requestedType", "Requested accommodation type", 255, false);
            f.nearby = text(request, "nearbyAddress", "Nearby property / residence", 255, false);
            f.department = text(request, "department", "Department", 255, false);
            f.designation = text(request, "designation", "Designation", 255, false);
            String childrenText = param(request, "children");
            if (!childrenText.isEmpty()) {
                if (!childrenText.matches("\\d{1,2}")) throw fail(400, "Number of children must be a number between 0 and 99.");
                f.children = Integer.parseInt(childrenText);
            }
            if (f.mobile != null && !f.mobile.matches("[0-9+\\- ]{6,20}")) throw fail(400, "Enter a valid contact number.");
            return f;
        }
    }

    /**
     * Edit of a request that is still Pending By HOD (HOD of the employee's team, or Super Admin), with the validation of the
     * employee request form. The duplicate rule is the same as on submit: no OTHER open request may exist for the employee.
     */
    private Object edit(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        int id = intParam(request, "id", 0);
        if (id < 1) throw fail(400, "A valid request ID is required.");
        if (!p.isAdmin() && !p.isHod()) throw fail(403, "HOD Approver or Super Admin access is required to edit a request.");
        Form f = Form.parse(request);
        Map<String, Object> row = one(c, "SELECT a.status AS status, a.emp_code AS employeeCode, a.types_of_quater AS quarterType FROM accom_request a WHERE a.accom_req_pk_id = ? AND a.isDeleted = 0", id);
        if (row == null) throw fail(404, "Request was not found.");
        // Single / Double; an older request that holds some other text may keep it unchanged.
        if (!"Single".equals(f.quarterType) && !"Double".equals(f.quarterType) && !java.util.Objects.equals(f.quarterType, row.get("quarterType")))
            throw fail(400, "Choose the accommodation type: Single or Double.");
        if (!p.isAdmin() && !inTeam(c, p, id)) throw fail(403, "This request is outside your HOD team.");
        String code = String.valueOf(row.get("employeeCode"));
        if (code.equalsIgnoreCase(p.employeeCode())) throw fail(403, "You cannot edit your own request here.");
        int current = row.get("status") == null ? 0 : ((Number) row.get("status")).intValue();
        if (current != PENDING_BY_HOD) throw fail(409, "REQ" + id + " can be edited only while it is Pending By HOD.");
        Map<String, Object> open = one(c, "SELECT a.accom_req_pk_id AS id, cc.common_constant_name AS status FROM accom_request a LEFT JOIN common_constant cc ON cc.common_constant_id = a.status "
                + "WHERE a.isDeleted = 0 AND a.emp_code = ? AND a.accom_req_pk_id <> ? AND a.status IN (" + BLOCKING_STATUSES + ") ORDER BY a.accom_req_pk_id DESC LIMIT 1", code, id);
        if (open != null) throw fail(409, "Employee " + code + " already has another open accommodation request REQ" + open.get("id") + " (" + open.get("status") + ").");
        int changed = update(c, "UPDATE accom_request SET reason = ?, nearBy_addr = ?, current_addr = ?, permanent_addr = ?, marital_status = ?, no_of_children = ?, mobile = ?, "
                + "employee_join = ?, types_of_quater = ? WHERE accom_req_pk_id = ? AND isDeleted = 0 AND status = ?",
                f.reason, f.nearby, f.currentAddress, f.permanentAddress, f.marital, f.children, f.mobile, f.joining, f.quarterType, id, PENDING_BY_HOD);
        if (changed != 1) throw fail(409, "REQ" + id + " was changed by someone else. Reload and try again.");
        return map("success", true, "id", id, "requestCode", "REQ" + id);
    }

    private Object create(Connection c, String employeeCode, HttpServletRequest request, boolean self) throws SQLException {
        Form f = Form.parse(request);
        String reason = f.reason, currentAddress = f.currentAddress, permanentAddress = f.permanentAddress, marital = f.marital, mobile = f.mobile,
                joining = f.joining, quarterType = f.quarterType, nearby = f.nearby;
        Integer children = f.children;
        if (!"Single".equals(quarterType) && !"Double".equals(quarterType)) throw fail(400, "Choose the accommodation type: Single or Double.");
        Map<String, Object> u = employee(c, employeeCode);
        if (u == null) throw fail(self ? 404 : 400, self ? "Your employee profile was not found." : "Employee " + employeeCode + " was not found.");
        String code = (String) u.get("employeeCode");
        Map<String, Object> open = openRequest(c, code);
        if (open != null) {
            throw fail(409, (self ? "You already have" : "Employee " + code + " already has") + " accommodation request REQ" + open.get("id") + " ("
                    + open.get("status") + "). A new request can be raised only after it is rejected or permanently vacated.");
        }
        Object loginId = u.get("loginId") == null || String.valueOf(u.get("loginId")).isEmpty() ? u.get("email") : u.get("loginId");
        Integer deptId = numeric(u.get("departmentId")), desgId = numeric(u.get("designationId"));
        int id = insert(c, "INSERT INTO accom_request (req_date, status, req_by, isDeleted, reason, nearBy_addr, DOJ, department_fk_id, designation_fk_id, "
                + "emp_code, mobile, current_addr, permanent_addr, department_name, designation_name, hod_name, marital_status, "
                + "no_of_children, employee_join, types_of_quater) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                today(), PENDING_BY_HOD, cap(loginId, 255), 0, reason, nearby, cap(u.get("dateOfJoining"), 255), deptId, desgId,
                code, mobile, currentAddress, permanentAddress, blankOr(u.get("department"), f.department), blankOr(u.get("designation"), f.designation),
                cap(u.get("hodEmail"), 255), marital, children, joining, quarterType);
        com.jindal.portal.api.Notifier.notify(c, code, true, "REQ" + id, "REQ" + id + ": request submitted",
                "Accommodation request REQ" + id + " has been submitted and is now Pending By HOD. You will be told at each step.");
        return map("success", true, "id", id, "requestCode", "REQ" + id, "status", "Pending By HOD", "employeeCode", code,
                "hodEmail", u.get("hodEmail"));
    }

    private static boolean inTeam(Connection c, Principal p, int id) throws SQLException {
        Scope team = Scope.resolve(p, "team", "a", "hod_name", false);
        List<Object> params = new ArrayList<>(team.params);
        params.add(0, id);
        return count(c, "SELECT COUNT(*) FROM accom_request a WHERE a.accom_req_pk_id = ? AND a.isDeleted = 0" + team.sql, params) == 1;
    }

    /** The profile value, or the typed one when the profile has none. */
    private static String blankOr(Object profile, String typed) {
        String p = profile == null ? "" : String.valueOf(profile).trim();
        return cap(p.isEmpty() ? typed : p, 255);
    }

    /** Profile values copied into varchar(255) request columns. */
    static String cap(Object value, int max) {
        if (value == null) return null;
        String s = String.valueOf(value);
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static Integer numeric(Object value) {
        return value != null && String.valueOf(value).matches("\\d{1,9}") ? Integer.valueOf(String.valueOf(value)) : null;
    }
}
