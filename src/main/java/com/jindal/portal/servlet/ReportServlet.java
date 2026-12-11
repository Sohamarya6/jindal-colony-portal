package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import com.jindal.portal.api.Scope;
import com.jindal.portal.security.Principal;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Management reports computed from live tables. Super Admin sees every module; Helpdesk sees
 * complaint reports limited to mapped categories. CSV exports use the same scope.
 */
@WebServlet(name = "ReportServlet", urlPatterns = "/api/reports/*")
public class ReportServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;
    private static final int EXPORT_LIMIT = 20000;

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String path = request.getPathInfo() == null ? "" : request.getPathInfo();
        if ("/export".equals(path)) { export(request, response); return; }
        respond(request, response, (c, p) -> {
            if (!"/summary".equals(path)) throw fail(404, "Unknown report.");
            Scope complaint = complaintScope(p);
            Range range = range(request);
            String cDate = dateExpr("a.complaint_date");
            List<Object> cp = new ArrayList<>(complaint.params);
            String cRange = range.sql(cDate, cp);
            Map<String, Object> out = map("view", complaint.view, "from", range.from, "to", range.to);
            out.put("complaintsByCategory", rows(c, "SELECT COALESCE(ac.asset_category_name, 'Uncategorised') AS category, COUNT(*) AS total, SUM(a.status = 7) AS pending, "
                    + "SUM(a.status = 9) AS assigned, SUM(a.status = 3) AS solved FROM complaint a LEFT JOIN asset_category ac ON ac.asset_category_pk_id = a.asset_category_fk_id "
                    + "WHERE a.isDeleted = 0" + complaint.sql + cRange + " GROUP BY ac.asset_category_name ORDER BY total DESC", cp));
            List<Object> mp = new ArrayList<>(complaint.params);
            out.put("complaintsByMonth", rows(c, "SELECT DATE_FORMAT(" + cDate + ", '%Y-%m') AS month, COUNT(*) AS raised, SUM(a.status = 3) AS solved FROM complaint a "
                    + "WHERE a.isDeleted = 0" + complaint.sql + " AND " + cDate + " >= DATE_SUB(DATE_FORMAT(CURDATE(), '%Y-%m-01'), INTERVAL 11 MONTH) "
                    + "GROUP BY DATE_FORMAT(" + cDate + ", '%Y-%m') ORDER BY month", mp));
            List<Object> ep = new ArrayList<>(complaint.params);
            String eRange = range.sql(cDate, ep);
            out.put("engineerWorkload", rows(c, "SELECT e.engineer_name AS engineer, SUM(a.status = 9) AS open, SUM(a.status = 3) AS solved, COUNT(*) AS total FROM complaint a "
                    + "JOIN engineer e ON e.engineer_pk_id = a.engineer_fk_id WHERE a.isDeleted = 0" + complaint.sql + eRange
                    + " GROUP BY e.engineer_pk_id, e.engineer_name ORDER BY open DESC, total DESC LIMIT 15", ep));
            if (p.isAdmin()) {
                List<Object> ap = new ArrayList<>();
                String aRange = range.sql(dateExpr("a.req_date"), ap);
                out.put("accommodationByStatus", rows(c, "SELECT a.status AS statusCode, COALESCE(cc.common_constant_name, CONCAT('Status ', a.status)) AS label, COUNT(*) AS value FROM accom_request a "
                        + "LEFT JOIN common_constant cc ON cc.common_constant_id = a.status WHERE a.isDeleted = 0" + aRange + " GROUP BY a.status, cc.common_constant_name ORDER BY value DESC", ap));
                List<Object> sp = new ArrayList<>();
                String sRange = range.sql(dateExpr("a.shift_req_date"), sp);
                out.put("shiftByStatus", rows(c, "SELECT a.status AS statusCode, COALESCE(cc.common_constant_name, CONCAT('Status ', a.status)) AS label, COUNT(*) AS value FROM shift_request a "
                        + "LEFT JOIN common_constant cc ON cc.common_constant_id = a.status WHERE a.isDeleted = 0" + sRange + " GROUP BY a.status, cc.common_constant_name ORDER BY value DESC", sp));
                out.put("occupancy", rows(c, "SELECT COALESCE(sa.sub_accommodation_name, 'Unmapped') AS subAccommodation, COUNT(*) AS flats, SUM(f.isBooked = 1) AS booked, "
                        + "SUM(COALESCE(f.isBooked, 0) = 0) AS vacant FROM flat f "
                        // Grouped derived tables (one pass per unindexed varchar map) instead of correlated
                        // subqueries per flat, which ran for minutes on MySQL 8. Same lowest-id rule as RegisterServlet.
                        + "LEFT JOIN (SELECT flat_fk_id, MIN(CAST(floor_fk_id AS UNSIGNED)) AS floor_id FROM floor_flat_map GROUP BY flat_fk_id) ffm ON ffm.flat_fk_id = CAST(f.flat_pk_id AS CHAR) "
                        + "LEFT JOIN (SELECT floor_fk_id, MIN(CAST(tower_fk_id AS UNSIGNED)) AS tower_id FROM tower_floor_map GROUP BY floor_fk_id) tfm ON tfm.floor_fk_id = CAST(ffm.floor_id AS CHAR) "
                        + "LEFT JOIN (SELECT tower_fk_id, MIN(CAST(sub_accommodation_fk_id AS UNSIGNED)) AS sub_id FROM sub_acco_tower_map GROUP BY tower_fk_id) stm ON stm.tower_fk_id = CAST(tfm.tower_id AS CHAR) "
                        + "LEFT JOIN sub_accommodation sa ON sa.sub_accommodation_pk_id = stm.sub_id "
                        + "WHERE f.isDeleted = 0 GROUP BY sa.sub_accommodation_name ORDER BY flats DESC"));
            }
            return out;
        });
    }

    private static Scope complaintScope(Principal p) {
        if (p.isAdmin()) return Scope.resolve(p, "all", "a", null, true);
        if (p.isHelpdesk()) return Scope.resolve(p, "category", "a", null, true);
        throw fail(403, "Reports are available to Super Admin and Helpdesk users.");
    }

    private static final class Range {
        String from, to;
        String sql(String expr, List<Object> params) {
            StringBuilder sb = new StringBuilder();
            if (from != null) { sb.append(" AND ").append(expr).append(" >= ?"); params.add(from); }
            if (to != null) { sb.append(" AND ").append(expr).append(" <= ?"); params.add(to); }
            return sb.toString();
        }
    }

    private static Range range(HttpServletRequest request) {
        Range r = new Range();
        String from = param(request, "from"), to = param(request, "to");
        if (from.matches("\\d{4}-\\d{2}-\\d{2}")) r.from = from;
        if (to.matches("\\d{4}-\\d{2}-\\d{2}")) r.to = to;
        return r;
    }

    private void export(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String type = param(request, "type");
        List<List<Object>> table = new ArrayList<>();
        respond(request, response, (c, p) -> {
            Range range = range(request);
            List<Object> params = new ArrayList<>();
            String sql;
            switch (type) {
                case "complaints": {
                    Scope s = complaintScope(p);
                    params.addAll(s.params);
                    sql = "SELECT CONCAT('CMP', a.complaint_pk_id) AS `Request ID`, a.complaint_date AS `Date`, a.emp_code AS `Employee Code`, " + Scope.nameExpr("u") + " AS `Employee`, "
                            + "f.flat_name AS `Flat`, ac.asset_category_name AS `Category`, sc.enggSubCategory_name AS `Subcategory`, a.remark AS `Description`, "
                            + "e.engineer_name AS `Engineer`, cc.common_constant_name AS `Status`, a.complaint_solved_date AS `Solved Date`"
                            + ComplaintServlet.FROM.replace(" LEFT JOIN common_constant pr ON pr.common_constant_id = a.priority_level", "").replace(" LEFT JOIN tower t ON t.tower_pk_id = a.tower_fk_id", "")
                            + s.sql + range.sql(dateExpr("a.complaint_date"), params) + " ORDER BY a.complaint_pk_id DESC";
                    break;
                }
                case "accommodation":
                    if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
                    sql = "SELECT CONCAT('REQ', a.accom_req_pk_id) AS `Request ID`, a.req_date AS `Date`, a.emp_code AS `Employee Code`, " + Scope.nameExpr("u") + " AS `Employee`, "
                            + "COALESCE(dg.desg_name, a.designation_name, u.designation) AS `Designation`, a.reason AS `Reason`, f.flat_name AS `Flat`, cc.common_constant_name AS `Status`, a.hod_name AS `HOD`"
                            + AccommodationRequestServlet.FROM + range.sql(dateExpr("a.req_date"), params) + " ORDER BY a.accom_req_pk_id DESC";
                    break;
                case "shift":
                    if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
                    sql = "SELECT CONCAT('SFTREQ', a.shift_req_pk_id) AS `Request ID`, a.shift_req_date AS `Date`, a.emp_code AS `Employee Code`, " + Scope.nameExpr("u") + " AS `Employee`, "
                            + "a.quarter_no AS `Current Quarter`, a.quarter_type AS `Requested Type`, a.reason_for_change AS `Reason`, cc.common_constant_name AS `Status`, a.hod_name AS `HOD` "
                            + "FROM shift_request a" + Scope.userJoin("u", "a.emp_code") + " LEFT JOIN common_constant cc ON cc.common_constant_id = a.status WHERE a.isDeleted = 0"
                            + range.sql(dateExpr("a.shift_req_date"), params) + " ORDER BY a.shift_req_pk_id DESC";
                    break;
                case "allotments":
                    if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
                    sql = "SELECT a.allotment_pk_id AS `Allotment ID`, a.emp_code AS `Employee Code`, " + Scope.nameExpr("u") + " AS `Employee`, f.flat_name AS `Flat`, t.tower_name AS `Tower`, "
                            + "a.booking_date AS `Booking Date`, a.vacant_date AS `Vacant Date`, IF(COALESCE(a.is_allocated, 0) = 0, 'Current', 'Vacated') AS `Allotment Status` FROM accommodation_allotment a"
                            + Scope.userJoin("u", "a.emp_code") + " LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id LEFT JOIN tower t ON t.tower_pk_id = a.tower_fk_id "
                            + "WHERE COALESCE(a.is_deleted, 0) = 0" + range.sql(dateExpr("a.booking_date"), params) + " ORDER BY a.allotment_pk_id DESC";
                    break;
                default: throw fail(400, "Unknown export type.");
            }
            params.add(EXPORT_LIMIT);
            List<Map<String, Object>> rows = rows(c, sql + " LIMIT ?", params);
            if (!rows.isEmpty()) table.add(new ArrayList<>(rows.get(0).keySet()));
            for (Map<String, Object> row : rows) table.add(new ArrayList<>(row.values()));
            return null;
        });
        if (response.getStatus() != 200) return;
        response.resetBuffer();
        response.setContentType("text/csv;charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"" + type + "-report.csv\"");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        PrintWriter out = response.getWriter();
        out.write('﻿');
        if (table.isEmpty()) out.write("No records\r\n");
        for (List<Object> line : table) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < line.size(); i++) {
                if (i > 0) sb.append(',');
                String v = line.get(i) == null ? "" : String.valueOf(line.get(i));
                if (v.matches("^[=+\\-@].*")) v = "'" + v; // neutralise spreadsheet formulas
                sb.append('"').append(v.replace("\"", "\"\"")).append('"');
            }
            out.write(sb.append("\r\n").toString());
        }
    }

    @SuppressWarnings("unused")
    private static void unused(Connection c) throws SQLException { }
}
