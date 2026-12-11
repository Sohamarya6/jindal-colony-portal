package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import com.jindal.portal.api.Allotments;
import com.jindal.portal.api.DecisionLog;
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
 * Read model of the Employee / HOD home (top-band layout). Nothing here changes data and every list is scoped on the server:
 * <ul>
 *   <li>{@code GET /api/home}: profile, current quarter, menu, the signed-in user's own requests and (HOD) the queue counts.
 *       An employee WITHOUT an active allotment ({@code is_allocated = 0}) gets only the latest accommodation request;
 *       complaints and shifting requests are returned only to an employee who holds a quarter.</li>
 *   <li>{@code GET /api/home/decisions}: HOD only; decisions logged under this HOD's login id.</li>
 * </ul>
 */
@WebServlet(name = "HomeServlet", urlPatterns = {"/api/home", "/api/home/*"})
public class HomeServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            String path = request.getPathInfo() == null ? "" : request.getPathInfo();
            switch (path) {
                case "":
                case "/": return home(c, p);
                case "/decisions": return decisions(c, p);
                default: throw fail(404, "Unknown home endpoint.");
            }
        });
    }

    private static int num(Object v) { return v == null ? 0 : ((Number) v).intValue(); }

    private Object home(Connection c, Principal p) throws SQLException {
        Map<String, Object> me = one(c, "SELECT u.emp_code AS employeeCode, " + Scope.nameExpr("u") + " AS name, u.designation, u.department, "
                + "COALESCE(NULLIF(u.mobile, ''), NULLIF(u.phone, '')) AS mobile, u.email, u.hod_name AS hodName, u.hod_emailId AS hodLogin, u.DOJ AS joined, "
                + "u.image_path AS imagePath FROM user u WHERE u.user_pk_id = ? AND u.is_deleted = 0", p.userId());
        if (me == null) throw fail(404, "Your employee profile was not found.");
        String code = (String) me.get("employeeCode");
        // An old image_path whose file is not on this server counts as "no photo" (the page then shows the initial).
        me.put("hasPhoto", ProfileServlet.photoFile(databaseConfig, me.get("imagePath")) != null);
        me.remove("imagePath");
        boolean quarterOpen = p.isAdmin() || com.jindal.portal.api.QuarterAccess.allowed(c, code);   // only employees on the quarter list see the quarter section
        Map<String, Object> quarter = quarterOpen ? Allotments.current(c, code) : null;
        boolean hasQuarter = quarter != null;
        boolean canComplain = quarterOpen && !hasQuarter && p.isEmployee() && Allotments.everHeld(c, code);   // moved out: complaints stay possible
        boolean past = hasQuarter || canComplain;
        boolean log = DecisionLog.ready(c);

        List<Map<String, Object>> items = new ArrayList<>();
        // Accommodation requests: a new employee sees only the latest one; an employee with a quarter sees all (closed ones are history).
        items.addAll(rows(c, "SELECT 'accommodation' AS kind, a.accom_req_pk_id AS id, CONCAT('REQ', a.accom_req_pk_id) AS code, a.req_date AS requestDate, a.status AS statusCode, "
                + "cc.common_constant_name AS status, a.reason AS reason, f.flat_name AS flat, "
                + (log ? "a.hod_decision_reason AS decisionReason, DATE_FORMAT(a.hod_decided_date, '%d/%m/%Y') AS decidedDate, " : "NULL AS decisionReason, NULL AS decidedDate, ")
                + "(SELECT al.booking_date FROM accommodation_allotment al WHERE al.flat_fk_id = f.flat_pk_id AND al.emp_code = a.emp_code AND COALESCE(al.is_deleted, 0) = 0 "
                + "ORDER BY al.allotment_pk_id DESC LIMIT 1) AS bookingDate "
                + "FROM accom_request a LEFT JOIN common_constant cc ON cc.common_constant_id = a.status LEFT JOIN flat f ON f.flat_pk_id = CAST(NULLIF(a.flat_fk_id, '') AS UNSIGNED) "
                + "WHERE a.isDeleted = 0 AND a.emp_code = ? ORDER BY a.accom_req_pk_id DESC LIMIT " + (past ? 20 : 1), code));
        if (hasQuarter) {
            items.addAll(rows(c, "SELECT 'shift' AS kind, a.shift_req_pk_id AS id, CONCAT('SFTREQ', a.shift_req_pk_id) AS code, a.shift_req_date AS requestDate, a.status AS statusCode, "
                    + "cc.common_constant_name AS status, a.reason_for_change AS reason, NULL AS decisionReason, NULL AS decidedDate, NULL AS flat, NULL AS bookingDate "
                    + "FROM shift_request a LEFT JOIN common_constant cc ON cc.common_constant_id = a.status WHERE a.isDeleted = 0 AND a.emp_code = ? ORDER BY a.shift_req_pk_id DESC LIMIT 20", code));
        }
        if (past) {
            List<Map<String, Object>> complaints = rows(c, "SELECT 'complaint' AS kind, a.complaint_pk_id AS id, CONCAT('CMP', a.complaint_pk_id) AS code, a.complaint_date AS requestDate, a.status AS statusCode, "
                    + "cc.common_constant_name AS status, a.description AS reason, COALESCE(NULLIF(a.comments, ''), a.remark) AS decisionReason, a.complaint_solved_date AS decidedDate, " + ComplaintServlet.expectedSelect(c) + " AS expectedDate, e.engineer_name AS engineer, NULL AS flat, NULL AS bookingDate "
                    + "FROM complaint a LEFT JOIN common_constant cc ON cc.common_constant_id = a.status LEFT JOIN engineer e ON e.engineer_pk_id = CAST(NULLIF(a.engineer_fk_id, '') AS UNSIGNED) "
                    + "WHERE a.isDeleted = 0 AND a.emp_code = ? ORDER BY a.complaint_pk_id DESC LIMIT 20", code);
            for (Map<String, Object> r : complaints) {
                r.put("history", rows(c, "SELECT h.assigned_date AS date, e.engineer_name AS engineer FROM engineer_history h LEFT JOIN engineer e ON e.engineer_pk_id = CAST(NULLIF(h.engineer_id, '') AS UNSIGNED) "
                        + "WHERE h.complaint_id = ? ORDER BY h.eng_history_pk_id", r.get("id")));
            }
            items.addAll(complaints);
        }

        List<String> menu = new ArrayList<>();
        menu.add("home");
        if (past) menu.add("requests");
        menu.add("news");
        menu.add("profile");
        if (p.isHod()) { menu.add("queue"); menu.add("decided"); }

        Map<String, Object> out = map("profile", me, "quarter", quarter, "hasQuarter", hasQuarter, "canComplain", canComplain, "canRequestQuarter", quarterOpen && !hasQuarter && p.isEmployee(), "isEmployee", p.isEmployee(),
                "menu", menu, "items", items, "role", p.primaryRoleLabel(), "isHod", p.isHod(), "decisionLog", log);
        if (p.isHod()) out.put("hod", hodStats(c, p, log));
        return out;
    }

    private Map<String, Object> hodStats(Connection c, Principal p, boolean log) throws SQLException {
        Scope team = Scope.resolve(p, "team", "a", "hod_name", false);
        List<Object> params = new ArrayList<>(team.params);
        Map<String, Object> w = one(c, "SELECT COUNT(*) AS waiting, MIN(STR_TO_DATE(a.req_date, '%d/%m/%Y')) AS oldest FROM accom_request a WHERE a.isDeleted = 0 AND a.status = 1" + team.sql, params);
        Map<String, Object> out = map("waiting", num(w.get("waiting")), "oldest", w.get("oldest"), "logReady", log, "approvedMonth", null, "rejectedMonth", null);
        if (log) {
            // Decisions logged by this HOD in the current month: approvals are those not (still) Rejected By HOD.
            List<Object> mp = new ArrayList<>(team.params);
            mp.add(0, p.hodKey());
            Map<String, Object> m = one(c, "SELECT COALESCE(SUM(a.status <> 4), 0) AS approved, COALESCE(SUM(a.status = 4), 0) AS rejected FROM accom_request a WHERE a.isDeleted = 0 "
                    + "AND a.hod_decided_by = ? AND a.hod_decided_date >= DATE_FORMAT(CURDATE(), '%Y-%m-01')" + team.sql, mp);
            out.put("approvedMonth", num(m.get("approved")));
            out.put("rejectedMonth", num(m.get("rejected")));
        }
        return out;
    }

    private Object decisions(Connection c, Principal p) throws SQLException {
        if (!p.isHod()) throw fail(403, "HOD access is required.");
        if (!DecisionLog.ready(c)) return map("rows", new ArrayList<>(), "logReady", false);
        List<Map<String, Object>> rows = rows(c, "SELECT a.accom_req_pk_id AS id, CONCAT('REQ', a.accom_req_pk_id) AS requestCode, a.emp_code AS employeeCode, " + Scope.nameExpr("u") + " AS employeeName, "
                + "a.status AS statusCode, cc.common_constant_name AS status, DATE_FORMAT(a.hod_decided_date, '%d/%m/%Y %H:%i') AS decidedDate, a.hod_decision_reason AS reason, a.req_date AS requestDate "
                + "FROM accom_request a" + Scope.userJoin("u", "a.emp_code") + " LEFT JOIN common_constant cc ON cc.common_constant_id = a.status "
                + "WHERE a.isDeleted = 0 AND a.hod_decided_by = ? AND a.hod_decided_date IS NOT NULL ORDER BY a.hod_decided_date DESC, a.accom_req_pk_id DESC LIMIT 100", p.hodKey());
        for (Map<String, Object> r : rows) r.put("decision", num(r.get("statusCode")) == 4 ? "Rejected" : "Approved");
        return map("rows", rows, "logReady", true);
    }
}
