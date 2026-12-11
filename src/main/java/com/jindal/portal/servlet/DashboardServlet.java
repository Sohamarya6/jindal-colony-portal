package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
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
 * Role-specific dashboard: Super Admin (all), Helpdesk (mapped complaint categories),
 * HOD (team) and Employee (own records). Every figure is a live COUNT under the same
 * scope rules as the module registers. Complaint/maintenance figures are split by
 * status (7 Pending, 9 Assign Engineer) so nothing is counted twice.
 */
@WebServlet(name = "DashboardServlet", urlPatterns = "/api/dashboard")
public class DashboardServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            List<String> views = new ArrayList<>();
            if (p.isAdmin()) views.add("all");
            if (p.isHelpdesk()) views.add("category");
            if (p.isHod()) views.add("team");
            if (p.isEmployee()) views.add("mine");
            if (views.isEmpty()) throw fail(403, "Your role has no dashboard data scope.");
            String view = views.contains(param(request, "view")) ? param(request, "view") : views.get(0);
            Map<String, Object> out = map("view", view, "views", views);
            List<Map<String, Object>> kpis = new ArrayList<>();
            List<Map<String, Object>> breakdown = new ArrayList<>();
            boolean complaintsOnly = "category".equals(view);
            Scope accom = complaintsOnly ? null : Scope.resolve(p, view, "a", "hod_name", false);
            Scope shift = complaintsOnly ? null : Scope.resolve(p, view, "a", "hod_name", false);
            Scope complaint = Scope.resolve(p, view, "a", null, true);

            switch (view) {
                case "all":
                    kpis.add(kpi("Pending Accommodation Requests", count(c, accom, "accom_request", "a.status IN (1, 2)"), "orange", "fa-house-circle-exclamation", "accommodation", "1,2", "Pending By HOD + Approved By HOD"));
                    kpis.add(kpi("Pending Shifting Requests", count(c, shift, "shift_request", "a.status IN (1, 2)"), "blue", "fa-right-left", "shift", "1,2", "Pending By HOD + Approved By HOD"));
                    kpis.add(kpi("Open Complaints", count(c, complaint, "complaint", "a.status = 7"), "green", "fa-clipboard-list", "complaints", "7", "Status: Pending"));
                    kpis.add(kpi("Engineer Assigned", count(c, complaint, "complaint", "a.status = 9"), "dark", "fa-screwdriver-wrench", "maintenance", "9", "Open service work with an engineer"));
                    kpis.add(kpi("Final Approved Requests", count(c, accom, "accom_request", "a.status = 5"), "yellow", "fa-key", "accommodation", "5", "Accommodation status: Final Approved"));
                    // Original portal (add-user.jsp): user_status 0 = active switch "Yes", 1 = deactivated.
                    kpis.add(kpi("Total Employees", count(c, "SELECT COUNT(*) FROM user WHERE is_deleted = 0 AND COALESCE(user_status, 0) = 0"), "cyan", "fa-users", "users", null, "All active employee accounts (whole company)"));
                    kpis.add(kpi("Quarters Allotted", count(c, "SELECT COUNT(*) FROM accommodation_allotment WHERE COALESCE(is_deleted, 0) = 0 AND COALESCE(is_allocated, 0) = 0"), "yellow", "fa-building", "accommodation", null, "Colony flats currently occupied"));
                    kpis.add(kpi("Engineers", count(c, "SELECT COUNT(*) FROM engineer WHERE COALESCE(is_Deleted, 0) = 0"), "teal", "fa-user-gear", "engineers", null, "Active engineer records"));
                    break;
                case "category":
                    kpis.add(kpi("Pending Complaints", count(c, complaint, "complaint", "a.status = 7"), "orange", "fa-clipboard-list", "maintenance", "7", "Awaiting engineer assignment"));
                    kpis.add(kpi("Engineer Assigned", count(c, complaint, "complaint", "a.status = 9"), "blue", "fa-screwdriver-wrench", "maintenance", "9", "Work in progress"));
                    kpis.add(kpi("Solved This Month", count(c, complaint, "complaint", "a.status = 3 AND DATE_FORMAT(" + dateExpr("a.complaint_solved_date") + ", '%Y-%m') = DATE_FORMAT(CURDATE(), '%Y-%m')"), "green", "fa-circle-check", "maintenance", "3", "Status: Solved"));
                    kpis.add(kpi("Mapped Categories", p.helpdeskCategories().size(), "teal", "fa-layer-group", "maintenance", null, "From helpdesk category mapping"));
                    break;
                case "team":
                    kpis.add(kpi("Accommodation · Awaiting My Review", count(c, accom, "accom_request", "a.status = 1"), "orange", "fa-house-circle-exclamation", "accommodation", "1", "Status: Pending By HOD"));
                    kpis.add(kpi("Shifting · Awaiting My Review", count(c, shift, "shift_request", "a.status = 1"), "blue", "fa-right-left", "shift", "1", "Status: Pending By HOD"));
                    kpis.add(kpi("Approved · With Admin", count(c, accom, "accom_request", "a.status = 2") + count(c, shift, "shift_request", "a.status = 2"), "green", "fa-clipboard-check", "accommodation", "2", "Status: Approved By HOD"));
                    kpis.add(kpi("Team Open Complaints", count(c, complaint, "complaint", "a.status IN (7, 9)"), "dark", "fa-screwdriver-wrench", "complaints", "7,9", "Pending + Engineer assigned"));
                    kpis.add(kpi("Team Members", count(c, "SELECT COUNT(*) FROM user WHERE is_deleted = 0 AND hod_emailId = ?", p.hodKey()), "cyan", "fa-users", "users", null, "Employees reporting to you"));
                    break;
                default:
                    kpis.add(kpi("My Accommodation Requests", count(c, accom, "accom_request", "1 = 1"), "orange", "fa-house", "accommodation", null, "All your requests"));
                    kpis.add(kpi("My Open Complaints", count(c, complaint, "complaint", "a.status IN (7, 9)"), "green", "fa-clipboard-list", "complaints", "7,9", "Pending + Engineer assigned"));
                    kpis.add(kpi("My Pending Shifting Requests", count(c, shift, "shift_request", "a.status IN (1, 2)"), "blue", "fa-right-left", "shift", "1,2", "Pending By HOD + Approved By HOD"));
                    kpis.add(kpi("My Solved Complaints", count(c, complaint, "complaint", "a.status = 3"), "teal", "fa-circle-check", "complaints", "3", "Status: Solved"));
                    out.put("allotment", one(c, "SELECT f.flat_name AS flat, t.tower_name AS tower, sa.sub_accommodation_name AS subAccommodation, a.booking_date AS bookingDate "
                            + "FROM accommodation_allotment a LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id LEFT JOIN tower t ON t.tower_pk_id = a.tower_fk_id "
                            + "LEFT JOIN sub_accommodation sa ON sa.sub_accommodation_pk_id = a.sub_accommodation_fk_id "
                            + "WHERE a.emp_code = ? AND COALESCE(a.is_deleted, 0) = 0 AND COALESCE(a.is_allocated, 0) = 0 ORDER BY a.allotment_pk_id DESC LIMIT 1", p.employeeCode()));
            }

            if (!complaintsOnly) {
                breakdown.add(map("module", "Accommodation", "page", "accommodation", "items", statusCounts(c, accom, "accom_request")));
                breakdown.add(map("module", "Shifting", "page", "shift", "items", statusCounts(c, shift, "shift_request")));
            }
            breakdown.add(map("module", "Complaints", "page", "complaints", "items", statusCounts(c, complaint, "complaint")));
            out.put("kpis", kpis);
            out.put("breakdown", breakdown);
            out.put("recent", recent(c, accom, shift, complaint));
            out.put("news", rows(c, "SELECT news_pk_id AS id, news_title AS title, news_post_date AS postedDate FROM news WHERE COALESCE(is_deleted, 0) = 0 ORDER BY news_pk_id DESC LIMIT 5"));
            return out;
        });
    }

    private static Map<String, Object> kpi(String label, int value, String tone, String icon, String page, String status, String hint) {
        return map("label", label, "value", value, "tone", tone, "icon", icon, "page", page, "status", status, "hint", hint);
    }

    private static int count(Connection c, Scope scope, String table, String condition) throws SQLException {
        return count(c, "SELECT COUNT(*) FROM " + table + " a WHERE a.isDeleted = 0 AND " + condition + scope.sql, scope.params);
    }

    private static List<Map<String, Object>> statusCounts(Connection c, Scope scope, String table) throws SQLException {
        return rows(c, "SELECT a.status AS statusCode, COALESCE(cc.common_constant_name, CONCAT('Status ', a.status)) AS label, COUNT(*) AS value FROM " + table
                + " a LEFT JOIN common_constant cc ON cc.common_constant_id = a.status WHERE a.isDeleted = 0" + scope.sql
                + " GROUP BY a.status, cc.common_constant_name ORDER BY COUNT(*) DESC", scope.params);
    }

    private static List<Map<String, Object>> recent(Connection c, Scope accom, Scope shift, Scope complaint) throws SQLException {
        List<Object> params = new ArrayList<>();
        List<String> parts = new ArrayList<>();
        if (accom != null) {
            parts.add("(SELECT 'Accommodation' AS type, 'accommodation' AS page, a.accom_req_pk_id AS id, CONCAT('REQ', a.accom_req_pk_id) AS requestCode, a.req_date AS requestDate, "
                    + "a.emp_code AS employeeCode, a.status AS statusCode, " + dateExpr("a.req_date") + " AS sortDate FROM accom_request a WHERE a.isDeleted = 0" + accom.sql
                    + " ORDER BY a.accom_req_pk_id DESC LIMIT 10)");
            params.addAll(accom.params);
            parts.add("(SELECT 'Shifting' AS type, 'shift' AS page, a.shift_req_pk_id AS id, CONCAT('SFTREQ', a.shift_req_pk_id) AS requestCode, a.shift_req_date AS requestDate, "
                    + "a.emp_code AS employeeCode, a.status AS statusCode, " + dateExpr("a.shift_req_date") + " AS sortDate FROM shift_request a WHERE a.isDeleted = 0" + shift.sql + " ORDER BY a.shift_req_pk_id DESC LIMIT 10)");
            params.addAll(shift.params);
        }
        parts.add("(SELECT 'Complaint' AS type, 'complaints' AS page, a.complaint_pk_id AS id, CONCAT('CMP', a.complaint_pk_id) AS requestCode, a.complaint_date AS requestDate, "
                + "CONVERT(a.emp_code USING latin1) AS employeeCode, a.status AS statusCode, " + dateExpr("a.complaint_date") + " AS sortDate FROM complaint a WHERE a.isDeleted = 0" + complaint.sql + " ORDER BY a.complaint_pk_id DESC LIMIT 10)");
        params.addAll(complaint.params);
        List<Map<String, Object>> rows = rows(c, "SELECT r.*, " + Scope.nameExpr("u") + " AS employeeName, cc.common_constant_name AS status FROM ("
                + String.join(" UNION ALL ", parts) + ") r" + Scope.userJoin("u", "r.employeeCode")
                + " LEFT JOIN common_constant cc ON cc.common_constant_id = r.statusCode ORDER BY r.sortDate DESC, r.id DESC LIMIT 12", params);
        for (Map<String, Object> row : rows) row.remove("sortDate");
        return rows;
    }
}
