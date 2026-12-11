package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Super Admin maintenance of the master lists the user forms draw from: department, designation, company and location.
 * Records are never deleted: "archive" sets the deleted flag. Renaming a department or designation also renames it on the
 * users that carry the old text (users store the text, not an id).
 */
@WebServlet(name = "MasterServlet", urlPatterns = "/api/masters")
public class MasterServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;

    /** type -> {table, id column, name column, description column (or null), deleted column, user column that stores the text (or null)} */
    static final Map<String, String[]> TYPES = new LinkedHashMap<>();
    static {
        TYPES.put("department", new String[]{"department", "dept_pk_id", "dept_name", null, "is_deleted", "department"});
        TYPES.put("designation", new String[]{"designation", "desg_pk_id", "desg_name", null, "is_deleted", "designation"});
        TYPES.put("company", new String[]{"company", "company_pk_id", "company_name", "company_desc", "is_Deleted", null});
        TYPES.put("location", new String[]{"location", "location_pk_id", "location_name", "location_desc", "is_Deleted", null});
    }

    private static String[] type(HttpServletRequest request) {
        String[] t = TYPES.get(param(request, "type"));
        if (t == null) throw fail(400, "type must be department, designation, company or location.");
        return t;
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
            String[] t = type(request);
            String desc = t[3] == null ? "NULL" : "TRIM(" + t[3] + ")";
            return map("rows", rows(c, "SELECT " + t[1] + " AS id, TRIM(" + t[2] + ") AS name, " + desc + " AS description FROM " + t[0]
                    + " WHERE COALESCE(" + t[4] + ", 0) = 0 AND " + t[2] + " IS NOT NULL AND TRIM(" + t[2] + ") <> '' ORDER BY " + t[2]), "hasDescription", t[3] != null);
        });
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
            String[] t = type(request);
            String action = param(request, "action");
            int id = intParam(request, "id", 0);
            if ("archive".equals(action)) {
                if (t[3] != null && count(c, "SELECT COUNT(*) FROM " + t[0] + " WHERE COALESCE(" + t[4] + ", 0) = 0 AND " + t[1] + " <> ?", id) < 1)
                    throw fail(409, "At least one " + param(request, "type") + " must stay active: new users are placed in the first one.");
                if (update(c, "UPDATE " + t[0] + " SET " + t[4] + " = 1 WHERE " + t[1] + " = ? AND COALESCE(" + t[4] + ", 0) = 0", id) != 1) throw fail(404, "Record was not found.");
                return map("success", true);
            }
            String name = text(request, "name", "Name", 255, true);
            String desc = t[3] == null ? null : text(request, "description", "Description", 255, false);
            Map<String, Object> clash = one(c, "SELECT " + t[1] + " AS id FROM " + t[0] + " WHERE COALESCE(" + t[4] + ", 0) = 0 AND LOWER(TRIM(" + t[2] + ")) = LOWER(?) AND " + t[1] + " <> ?", name, id);
            if (clash != null) throw fail(409, "\"" + name + "\" already exists.");
            if ("add".equals(action)) {
                int newId = t[3] == null
                        ? insert(c, "INSERT INTO " + t[0] + " (" + t[2] + ", " + t[4] + ") VALUES (?, 0)", name)
                        : insert(c, "INSERT INTO " + t[0] + " (" + t[2] + ", " + t[3] + ", " + t[4] + ") VALUES (?, ?, 0)", name, desc);
                return map("success", true, "id", newId);
            }
            if (!"edit".equals(action)) throw fail(400, "Unsupported action.");
            Map<String, Object> old = one(c, "SELECT TRIM(" + t[2] + ") AS name FROM " + t[0] + " WHERE " + t[1] + " = ? AND COALESCE(" + t[4] + ", 0) = 0", id);
            if (old == null) throw fail(404, "Record was not found.");
            c.setAutoCommit(false);
            try {
                if (t[3] == null) update(c, "UPDATE " + t[0] + " SET " + t[2] + " = ? WHERE " + t[1] + " = ?", name, id);
                else update(c, "UPDATE " + t[0] + " SET " + t[2] + " = ?, " + t[3] + " = ? WHERE " + t[1] + " = ?", name, desc, id);
                int users = 0;
                if (t[5] != null && !name.equals(old.get("name")))
                    users = update(c, "UPDATE user SET " + t[5] + " = ? WHERE TRIM(" + t[5] + ") = ?", name, old.get("name"));
                c.commit();
                return map("success", true, "usersUpdated", users);
            } catch (RuntimeException | java.sql.SQLException e) {
                c.rollback();
                throw e;
            }
        });
    }
}
