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
 * Helpdesk lookup / global search across employees, requests and quarters. Each group is
 * evaluated under the caller's own scopes, so the search never widens access.
 */
@WebServlet(name = "SearchServlet", urlPatterns = "/api/search")
public class SearchServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;
    private static final int LIMIT = 8;

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            String q = param(request, "q");
            if (q.length() < 2) throw fail(400, "Enter at least 2 characters to search.");
            if (q.length() > 80) throw fail(400, "Search text is too long.");
            String digits = q.toUpperCase().replaceAll("^(SFTREQ|SFTR|REQ|CMP)", "");
            Integer id = digits.matches("\\d{1,10}") ? Integer.valueOf(digits) : null;
            List<Map<String, Object>> requests = new ArrayList<>();
            if (!q.toUpperCase().startsWith("CMP")) {
                requests.addAll(find(c, p, q, id, "accom_request", "accom_req_pk_id", "REQ", "req_date", "hod_name", false, "Accommodation", "accommodation"));
                requests.addAll(find(c, p, q, id, "shift_request", "shift_req_pk_id", "SFTREQ", "shift_req_date", "hod_name", false, "Shifting", "shift"));
            }
            if (!q.toUpperCase().startsWith("REQ") && !q.toUpperCase().startsWith("SFT")) {
                requests.addAll(find(c, p, q, id, "complaint", "complaint_pk_id", "CMP", "complaint_date", null, true, "Complaint", "complaints"));
            }
            Map<String, Object> out = map("query", q, "requests", requests);
            if (p.isAdmin() || p.isHod()) {
                List<Object> params = new ArrayList<>();
                String where = " WHERE u.is_deleted = 0 AND (u.emp_code LIKE ? OR " + Scope.nameExpr("u") + " LIKE ? OR u.email LIKE ?)";
                for (int i = 0; i < 3; i++) params.add(like(q));
                if (!p.isAdmin()) { where += " AND u.hod_emailId = ?"; params.add(p.hodKey()); }
                params.add(LIMIT);
                out.put("employees", rows(c, "SELECT u.user_pk_id AS id, u.emp_code AS employeeCode, " + Scope.nameExpr("u") + " AS name, u.email, u.department FROM user u"
                        + where + " ORDER BY u.emp_code LIMIT ?", params));
            }
            if (p.isAdmin()) {
                out.put("flats", rows(c, "SELECT f.flat_pk_id AS id, f.flat_name AS flat, f.isBooked AS booked, al.emp_code AS occupantCode, " + Scope.nameExpr("u") + " AS occupantName "
                        + "FROM flat f LEFT JOIN accommodation_allotment al ON al.allotment_pk_id = (SELECT MAX(x.allotment_pk_id) FROM accommodation_allotment x "
                        + "WHERE x.flat_fk_id = f.flat_pk_id AND COALESCE(x.is_deleted, 0) = 0 AND COALESCE(x.is_allocated, 0) = 0)" + Scope.userJoin("u", "al.emp_code")
                        + " WHERE f.isDeleted = 0 AND f.flat_name LIKE ? ORDER BY f.flat_name LIMIT ?", like(q), LIMIT));
            }
            return out;
        });
    }

    private static List<Map<String, Object>> find(Connection c, Principal p, String q, Integer id, String table, String pk, String prefix, String dateCol,
            String hodColumn, boolean complaint, String type, String page) throws SQLException {
        List<String> views = Scope.views(p, complaint);
        if (views.isEmpty()) return new ArrayList<>();
        Scope scope = Scope.resolve(p, views.get(0), "a", hodColumn, complaint);
        List<Object> params = new ArrayList<>();
        String match;
        if (id != null) { match = " AND (a." + pk + " = ? OR a.emp_code = ?)"; params.add(id); params.add(q); }
        else { match = " AND (a.emp_code LIKE ? OR " + Scope.nameExpr("u") + " LIKE ?)"; params.add(like(q)); params.add(like(q)); }
        params.addAll(scope.params);
        params.add(LIMIT);
        return rows(c, "SELECT '" + type + "' AS type, '" + page + "' AS page, a." + pk + " AS id, CONCAT('" + prefix + "', a." + pk + ") AS requestCode, a." + dateCol
                + " AS requestDate, a.emp_code AS employeeCode, " + Scope.nameExpr("u") + " AS employeeName, cc.common_constant_name AS status FROM " + table + " a"
                + Scope.userJoin("u", "a.emp_code") + " LEFT JOIN common_constant cc ON cc.common_constant_id = a.status WHERE a.isDeleted = 0" + match + scope.sql
                + " ORDER BY a." + pk + " DESC LIMIT ?", params);
    }
}
