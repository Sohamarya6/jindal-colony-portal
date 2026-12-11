package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import com.jindal.portal.api.Scope;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Super Admin: the list of employees who may open the quarter section (table quarter_access).
 * An empty list means no restriction. GET lists (or downloads with format=csv); POST add / remove / replace.
 */
@WebServlet(name = "QuarterAccessServlet", urlPatterns = "/api/quarter-access")
public class QuarterAccessServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;
    private static final String FROM = " FROM quarter_access qa LEFT JOIN user u ON u.user_pk_id = (SELECT MAX(x.user_pk_id) FROM user x WHERE x.emp_code = qa.emp_code AND COALESCE(x.is_deleted, 0) = 0)";

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
            List<Object> params = new ArrayList<>();
            String where = "";
            String q = param(request, "q");
            if (!q.isEmpty()) { where = " WHERE (qa.emp_code LIKE ? OR " + Scope.nameExpr("u") + " LIKE ?)"; params.add(like(q)); params.add(like(q)); }
            String select = "SELECT qa.emp_code AS code, " + Scope.nameExpr("u") + " AS name, u.user_pk_id IS NOT NULL AS isUser, (SELECT GROUP_CONCAT(DISTINCT f.flat_name ORDER BY f.flat_name SEPARATOR ', ') FROM accommodation_allotment a JOIN flat f ON f.flat_pk_id = a.flat_fk_id WHERE a.emp_code = qa.emp_code AND COALESCE(a.is_deleted, 0) = 0 AND COALESCE(a.is_allocated, 0) = 0) AS quarter, DATE_FORMAT(qa.added_date, '%d/%m/%Y') AS added" + FROM + where + " ORDER BY qa.emp_code";
            if ("csv".equals(param(request, "format"))) {
                StringBuilder out = new StringBuilder(UserAdminServlet.line(Arrays.asList("employee_code", "name", "portal_user", "quarter", "added")));
                for (Map<String, Object> r : rows(c, select + " LIMIT 50000", params))
                    out.append(UserAdminServlet.line(Arrays.asList(r.get("code"), r.get("name"), ((Number) r.get("isUser")).intValue() == 1 ? "yes" : "no", r.get("quarter"), r.get("added"))));
                UserAdminServlet.csv(response, "quarter-access.csv", out.toString());
                return null;
            }
            int total = count(c, "SELECT COUNT(*)" + FROM + where, params);
            int page = page(request), size = pageSize(request);
            List<Object> pageParams = new ArrayList<>(params);
            pageParams.add(size); pageParams.add((page - 1) * size);
            Map<String, Object> out = paged(rows(c, select + " LIMIT ? OFFSET ?", pageParams), total, page, size, "all");
            out.put("listed", count(c, "SELECT COUNT(*) FROM quarter_access"));
            return out;
        });
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
            String action = param(request, "action");
            switch (action) {
                case "remove": {
                    String code = param(request, "code");
                    if (update(c, "DELETE FROM quarter_access WHERE emp_code = ?", code) != 1) throw fail(404, "That employee code is not on the list.");
                    return map("success", true, "listed", count(c, "SELECT COUNT(*) FROM quarter_access"));
                }
                case "add": {
                    Set<String> codes = codes(param(request, "codes"));
                    int added = 0;
                    for (String code : codes) added += update(c, "INSERT IGNORE INTO quarter_access (emp_code) VALUES (?)", code);
                    return map("success", true, "added", added, "alreadyListed", codes.size() - added, "notUsers", notUsers(c, codes), "listed", count(c, "SELECT COUNT(*) FROM quarter_access"));
                }
                case "replace": {
                    Set<String> codes = codes(param(request, "codes"));
                    c.setAutoCommit(false);
                    try {
                        update(c, "DELETE FROM quarter_access");
                        for (String code : codes) update(c, "INSERT INTO quarter_access (emp_code) VALUES (?)", code);
                        c.commit();
                    } catch (SQLException | RuntimeException e) {
                        c.rollback();
                        throw e;
                    } finally {
                        c.setAutoCommit(true);
                    }
                    return map("success", true, "listed", codes.size(), "notUsers", notUsers(c, codes));
                }
                default: throw fail(400, "Unsupported action.");
            }
        });
    }

    /** Codes pasted as a column from Excel (or separated by commas, semicolons or spaces); duplicates are dropped, empty input is refused. */
    private static Set<String> codes(String raw) {
        Set<String> out = new LinkedHashSet<>();
        for (String t : raw.split("[\\s,;]+")) {
            if (t.isEmpty()) continue;
            if (!t.matches("[A-Za-z0-9._\\-]{1,100}")) throw fail(400, "\"" + (t.length() > 40 ? t.substring(0, 40) + "…" : t) + "\" is not a valid employee code.");
            out.add(t);
        }
        if (out.isEmpty()) throw fail(400, "Enter at least one employee code.");
        if (out.size() > 5000) throw fail(400, "At most 5000 codes at a time.");
        return out;
    }

    /** Listed codes that have no portal account yet (they are still saved; the account can be created later). */
    private static List<String> notUsers(Connection c, Set<String> codes) throws SQLException {
        List<String> missing = new ArrayList<>();
        for (String code : codes) {
            if (count(c, "SELECT COUNT(*) FROM user WHERE emp_code = ? AND COALESCE(is_deleted, 0) = 0", code) < 1) missing.add(code);
            if (missing.size() >= 50) break;
        }
        return missing;
    }
}
