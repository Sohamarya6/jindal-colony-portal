package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import com.jindal.portal.api.Scope;
import com.jindal.portal.api.UserOps;
import com.jindal.portal.security.PortalRole;
import com.jindal.portal.security.Principal;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.servlet.annotation.MultipartConfig;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.Part;

/**
 * Super Admin tools for the employee directory: Add New user, CSV download / template / upload (preview, then confirm),
 * the read-only duplicate employee-code report and the read-only email-fill preview.
 * Nothing here ever reads or writes an existing password.
 */
@WebServlet(name = "UserAdminServlet", urlPatterns = {"/api/user-admin", "/api/user-admin/*"})
@MultipartConfig(maxFileSize = 2 * 1024 * 1024, maxRequestSize = 3 * 1024 * 1024)
public class UserAdminServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;
    private static final int MAX_ROWS = 2000;
    private static final List<String> HEADERS = Arrays.asList("employee_code", "first_name", "last_name", "email", "mobile", "phone", "ext_no", "designation", "department",
            "date_of_joining", "date_of_grade", "gender", "marital_status", "hod_login_id", "role");
    private static final String VALID_EMAIL_SQL = "'^[^ @]+@[^ @]+[.][^ @]+$'";

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            admin(p);
            String path = request.getPathInfo() == null ? "" : request.getPathInfo();
            switch (path) {
                case "/lookups": return lookups(c);
                case "/hod": return hodLookup(c, param(request, "login"));
                case "/export": csv(response, "users-export.csv", export(c, request)); return null;
                case "/template": csv(response, "users-template.csv", template()); return null;
                case "/duplicates": return duplicates(c, request, response);
                case "/email-preview": return emailPreview(c);
                default: throw fail(404, "Unknown endpoint.");
            }
        });
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            admin(p);
            switch (param(request, "action")) {
                case "add": return add(c, p, request);
                case "csv-preview": return importCsv(c, p, request, false);
                case "csv-confirm": return importCsv(c, p, request, true);
                case "reset-password": return resetPassword(c, p, request);
                default: throw fail(400, "Unsupported action.");
            }
        });
    }

    /** Super Admin sets a new password for an employee: the one typed twice, or a generated temporary one shown once. Stored as BCrypt. */
    private Object resetPassword(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        int id = intParam(request, "id", 0);
        Map<String, Object> u = one(c, "SELECT user_pk_id, emp_code, user_id FROM user WHERE user_pk_id = ? AND is_deleted = 0", id);
        if (u == null) throw fail(404, "Employee not found.");
        String pw = param(request, "password"), pw2 = param(request, "repeatPassword");
        boolean typed = !pw.isEmpty() || !pw2.isEmpty();
        if (typed) {
            if (!pw.equals(pw2)) throw fail(400, "Password and Repeat Password do not match.");
            if (pw.length() < 8 || pw.length() > 72) throw fail(400, "The password must be 8 to 72 characters.");
        }
        String temp = typed ? pw : UserOps.tempPassword();
        update(c, "UPDATE user SET password = ?, must_change_password = 1, modify_date = NOW(), modify_by = ? WHERE user_pk_id = ?", org.mindrot.jbcrypt.BCrypt.hashpw(temp, org.mindrot.jbcrypt.BCrypt.gensalt(10)), p.employeeCode(), id);
        return map("success", true, "employeeCode", u.get("emp_code"), "loginId", u.get("user_id"), "tempPassword", typed ? null : temp, "passwordSet", typed);
    }

    private static void admin(Principal p) { if (!p.isAdmin()) throw fail(403, "Super Admin access is required."); }

    // ------------------------------------------------------------------ lookups

    private Object lookups(Connection c) throws SQLException {
        List<String> desg = new ArrayList<>(), dept = new ArrayList<>();
        for (Map<String, Object> r : rows(c, "SELECT DISTINCT TRIM(desg_name) AS n FROM designation WHERE COALESCE(is_deleted, 0) = 0 AND desg_name IS NOT NULL AND TRIM(desg_name) <> '' ORDER BY 1")) desg.add((String) r.get("n"));
        for (Map<String, Object> r : rows(c, "SELECT DISTINCT TRIM(dept_name) AS n FROM department WHERE COALESCE(is_deleted, 0) = 0 AND dept_name IS NOT NULL AND TRIM(dept_name) <> '' ORDER BY 1")) dept.add((String) r.get("n"));
        List<Map<String, Object>> companies = rows(c, "SELECT company_pk_id AS id, TRIM(company_name) AS name FROM company WHERE COALESCE(is_Deleted, 0) = 0 ORDER BY company_name");
        List<Map<String, Object>> locations = rows(c, "SELECT location_pk_id AS id, TRIM(location_name) AS name FROM location WHERE COALESCE(is_Deleted, 0) = 0 ORDER BY location_name");
        return map("companies", companies, "locations", locations, "designations", desg, "departments", dept, "genders", UserOps.GENDERS, "maritalStatuses", UserOps.MARITAL, "roles", UserOps.GRANTABLE, "addRoles", addRoles());
    }

    // ------------------------------------------------------------------ add one user

    private static Map<String, String> addInput(HttpServletRequest r) {
        Map<String, String> in = new HashMap<>();
        in.put("employee_code", param(r, "employeeCode"));
        in.put("first_name", param(r, "firstName"));
        in.put("last_name", param(r, "lastName"));
        in.put("email", param(r, "email"));
        in.put("mobile", param(r, "mobile"));
        in.put("phone", param(r, "phone"));
        in.put("ext_no", param(r, "extension"));
        in.put("designation", param(r, "designation"));
        in.put("department", param(r, "department"));
        in.put("date_of_joining", param(r, "dateOfJoining"));
        in.put("date_of_grade", param(r, "dateOfGrade"));
        in.put("gender", param(r, "gender"));
        in.put("marital_status", param(r, "maritalStatus"));
        in.put("hod_login_id", param(r, "hodLoginId"));
        in.put("company_id", param(r, "companyId"));
        in.put("company_name", param(r, "companyName"));
        in.put("location_id", param(r, "locationId"));
        return in;
    }

    /** Roles of the Add New screen as {value,label}: the label is the database role name shown in the original screen. */
    private static List<Map<String, Object>> addRoles() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String r : UserOps.ADD_ROLES) out.add(map("value", r, "label", com.jindal.portal.security.PortalRole.valueOf(r).databaseName()));
        return out;
    }

    /** HOD name for a login id (Add New fills "HOD Name" from the HOD e-mail / login id). */
    private Object hodLookup(Connection c, String login) throws SQLException {
        if (login.isEmpty() || login.length() > 255) throw fail(400, "Enter the HOD e-mail ID.");
        Map<String, Object> h = com.jindal.portal.api.UserOps.findHod(c, login);
        if (h == null) throw fail(404, "No active employee has this HOD e-mail ID, login id or employee code.");
        return map("name", h.get("name"), "loginId", h.get("loginId"));
    }

    private Object add(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        Map<String, Object> cols = UserOps.clean(c, addInput(request), null, true);
        Set<String> roles = UserOps.roleSet(param(request, "role"), UserOps.ADD_ROLES);
        if (roles.isEmpty()) roles.add("USER");
        // Password: typed twice (at least 8 characters), or left empty for a generated temporary one shown once after saving.
        String pw = param(request, "password"), pw2 = param(request, "repeatPassword");
        boolean typed = !pw.isEmpty() || !pw2.isEmpty();
        if (typed) {
            if (!pw.equals(pw2)) throw fail(400, "Password and Repeat Password do not match.");
            if (pw.length() < 8 || pw.length() > 72) throw fail(400, "The password must be 8 to 72 characters.");
        }
        // Optional profile picture: validated before anything is written (JPG / PNG, 2 MB), stored after the user exists.
        byte[] photo = null; String ext = null;
        try {
            Part part = request.getContentType() != null && request.getContentType().toLowerCase().startsWith("multipart/") ? request.getPart("photo") : null;
            if (part != null && part.getSize() > 0) {
                if (part.getSize() > ProfileServlet.MAX_PHOTO) throw fail(400, "The photo must be 2 MB or smaller.");
                try (InputStream in = part.getInputStream()) { photo = in.readNBytes(ProfileServlet.MAX_PHOTO + 1); }
                ext = ProfileServlet.imageExt(photo);
                if (photo.length > ProfileServlet.MAX_PHOTO || ext == null) throw fail(400, "The photo must be a JPG or PNG image of 2 MB or less.");
            }
        } catch (IOException | IllegalStateException | javax.servlet.ServletException e) {
            throw fail(400, "The photo must be a JPG or PNG image of 2 MB or less.");
        }
        String temp = typed ? pw : UserOps.tempPassword();
        c.setAutoCommit(false);
        int id;
        try {
            id = UserOps.insertUser(c, cols, roles, temp, p.employeeCode());
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
        String photoNote = null;
        if (photo != null) {   // second step: a failure here leaves the user created and says so
            try {
                String base = databaseConfig.property("documents.basePath");
                if (base == null) throw new IOException("documents.basePath is not configured");
                java.nio.file.Path root = java.nio.file.Paths.get(base).toAbsolutePath().normalize();
                String rel = new java.text.SimpleDateFormat("yyyyMM").format(new java.util.Date()) + "/" + String.valueOf(cols.get("employee_code")).replaceAll("[^A-Za-z0-9_-]", "_") + "-" + System.currentTimeMillis() + "." + ext;
                java.nio.file.Path target = root.resolve(rel).normalize();
                if (!target.startsWith(root)) throw new IOException("invalid path");
                java.nio.file.Files.createDirectories(target.getParent());
                java.nio.file.Files.write(target, photo);
                update(c, "UPDATE user SET image_path = ? WHERE user_pk_id = ?", rel, id);
            } catch (IOException | SQLException e) { photoNote = "The employee was added, but the photo could not be saved (" + e.getMessage() + "). Add it later from Edit."; }
        }
        String email = (String) cols.get("email");
        return map("success", true, "id", id, "employeeCode", cols.get("employee_code"), "loginId", email != null ? email : cols.get("employee_code"),
                "tempPassword", typed ? null : temp, "passwordSet", typed, "photoSaved", photo != null && photoNote == null, "photoNote", photoNote);
    }
    // ------------------------------------------------------------------ CSV

    /** The uploaded "file" part of a multipart request parsed as CSV (shared with the complaints import). */
    static List<List<String>> readTable(HttpServletRequest request) throws IOException {
        Part part;
        try { part = request.getPart("file"); } catch (IllegalStateException | javax.servlet.ServletException e) { throw fail(400, "The file is too large (2 MB at most)."); }
        if (part == null || part.getSize() == 0) throw fail(400, "Choose a CSV file.");
        String name = part.getSubmittedFileName() == null ? "" : part.getSubmittedFileName().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".csv")) throw fail(400, "Upload a .csv file (in Excel use Save As > CSV UTF-8).");
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (InputStream in = part.getInputStream()) { in.transferTo(buf); }
        List<List<String>> table = parseCsv(new String(buf.toByteArray(), StandardCharsets.UTF_8));
        if (table.isEmpty()) throw fail(400, "The file is empty.");
        return table;
    }

    static String cell(Object v) {
        if (v == null) return "";
        String s = String.valueOf(v).trim();
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) s = "'" + s;   // spreadsheet formula guard; import strips it
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) s = "\"" + s.replace("\"", "\"\"") + "\"";
        return s;
    }

    static String line(List<?> cells) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) { if (i > 0) sb.append(','); sb.append(cell(cells.get(i))); }
        return sb.append("\r\n").toString();
    }

    static void csv(HttpServletResponse response, String filename, String body) throws IOException {
        response.setContentType("text/csv;charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");
        PrintWriter w = response.getWriter();
        w.write('﻿');
        w.write(body);
    }

    private String template() {
        List<String> sample = Arrays.asList("E12345", "Asha", "Verma", "asha.verma@example.com", "9876543210", "", "", "Engineer", "Maintenance", "2026-01-15", "", "Female", "Single", "hod.login@example.com", "USER");
        return line(HEADERS) + line(sample)
                + line(Arrays.asList("# Delete this example row. One row per employee. Blank cell on an existing employee = leave unchanged. Passwords are never read from this file.", "", "", "", "", "", "", "", "", "", "", "", "", "", ""));
    }

    private String export(Connection c, HttpServletRequest request) throws SQLException {
        StringBuilder where = new StringBuilder(" FROM user u WHERE u.is_deleted = 0");
        List<Object> params = new ArrayList<>();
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
        List<Map<String, Object>> rows = rows(c, "SELECT " + UserOps.CURRENT_COLS + ", (SELECT GROUP_CONCAT(DISTINCT REPLACE(r.role_name, 'ROLE_', '') ORDER BY r.role_pk_id SEPARATOR '|') FROM user_roles ur "
                + "JOIN role r ON r.role_pk_id = CAST(ur.role_fk_id AS UNSIGNED) WHERE ur.user_fk_id = CAST(u.user_pk_id AS CHAR)) AS role" + where + " ORDER BY u.user_pk_id LIMIT 20000", params);
        StringBuilder sb = new StringBuilder();
        List<String> header = new ArrayList<>(HEADERS);
        header.add("status");
        sb.append(line(header));
        for (Map<String, Object> r : rows) {
            List<Object> cells = new ArrayList<>();
            for (String h : HEADERS) cells.add(r.get(h));
            cells.add(Integer.valueOf(1).equals(r.get("user_status")) ? "Deactivated" : "Active");
            sb.append(line(cells));
        }
        return sb.toString();
    }

    /** Minimal RFC 4180 parser: quoted cells, doubled quotes, CRLF / LF, UTF-8 BOM, comma or semicolon separator. */
    static List<List<String>> parseCsv(String text) {
        if (text.startsWith("﻿")) text = text.substring(1);
        int nl = text.indexOf('\n');
        String first = nl < 0 ? text : text.substring(0, nl);
        char sep = first.indexOf(',') < 0 && first.indexOf(';') >= 0 ? ';' : ',';
        List<List<String>> out = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') { if (i + 1 < text.length() && text.charAt(i + 1) == '"') { cur.append('"'); i++; } else quoted = false; }
                else cur.append(ch);
            } else if (ch == '"') quoted = true;
            else if (ch == sep) { row.add(cur.toString()); cur.setLength(0); }
            else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                row.add(cur.toString()); cur.setLength(0);
                out.add(row); row = new ArrayList<>();
            } else cur.append(ch);
        }
        if (cur.length() > 0 || !row.isEmpty()) { row.add(cur.toString()); out.add(row); }
        return out;
    }

    private static final class Outcome {
        int line; String code; String action; String message; Map<String, Object> cols; Set<String> roles; int userId; String loginId;
        Map<String, Object> view() { return map("line", line, "employeeCode", code, "action", action, "message", message); }
    }

    private Object importCsv(Connection c, Principal p, HttpServletRequest request, boolean confirm) throws SQLException, IOException {
        List<List<String>> table = readTable(request);
        List<String> head = new ArrayList<>();
        for (String h : table.get(0)) head.add(h.trim().toLowerCase(Locale.ROOT).replace(' ', '_'));
        if (!head.contains("employee_code")) throw fail(400, "The first row must be the header row with an employee_code column. Download the template.");
        for (String h : head) if (!h.isEmpty() && !HEADERS.contains(h) && !h.equals("status")) throw fail(400, "Unknown column \"" + h + "\". Use the template columns.");
        if (table.size() - 1 > MAX_ROWS) throw fail(400, "At most " + MAX_ROWS + " rows per upload.");

        List<Outcome> outs = new ArrayList<>();
        Set<String> seenCodes = new HashSet<>(), seenLogins = new HashSet<>();
        for (int i = 1; i < table.size(); i++) {
            List<String> cells = table.get(i);
            Map<String, String> in = new HashMap<>();
            boolean blank = true;
            for (int k = 0; k < head.size(); k++) {
                String v = k < cells.size() ? cells.get(k) : "";
                if (!v.trim().isEmpty()) blank = false;
                in.put(head.get(k), v);
            }
            String first = cells.isEmpty() ? "" : cells.get(0).trim();
            if (blank || first.startsWith("#")) continue;
            Outcome o = new Outcome();
            o.line = i + 1;
            o.code = UserOps.raw(in, "employee_code");
            try {
                if (o.code.isEmpty()) throw fail(400, "Employee code is required.");
                if (!seenCodes.add(o.code.toLowerCase(Locale.ROOT))) throw fail(400, "Employee code " + o.code + " appears more than once in this file.");
                List<Map<String, Object>> existing = rows(c, "SELECT " + UserOps.CURRENT_COLS + " FROM user u WHERE u.is_deleted = 0 AND u.emp_code = ?", o.code);
                if (existing.size() > 1) throw fail(400, "Employee code " + o.code + " exists on " + existing.size() + " portal records; fix the duplicate in the portal first.");
                if (existing.isEmpty()) {
                    o.cols = UserOps.clean(c, in, null, false);
                    o.roles = UserOps.roleSet(UserOps.raw(in, "role"));
                    if (o.roles.isEmpty()) o.roles.add("USER");
                    o.loginId = (String) (o.cols.get("email") != null ? o.cols.get("email") : o.cols.get("employee_code"));
                    UserOps.checkNew(c, o.cols);
                    if (!seenLogins.add(o.loginId.toLowerCase(Locale.ROOT))) throw fail(409, "Login id " + o.loginId + " appears more than once in this file.");
                    o.action = "add"; o.message = "New employee, role " + String.join("|", o.roles);
                } else {
                    Map<String, Object> cur = existing.get(0);
                    o.userId = ((Number) cur.get("id")).intValue();
                    o.cols = UserOps.clean(c, in, cur, false);
                    Object hod = o.cols.get("hod_emailId");
                    if (hod != null && String.valueOf(hod).equalsIgnoreCase(String.valueOf(cur.get("login_id")))) throw fail(400, "An employee cannot be their own HOD.");
                    if (o.cols.isEmpty()) { o.action = "unchanged"; o.message = "No change"; }
                    else {
                        List<String> changed = new ArrayList<>(o.cols.keySet());
                        changed.removeIf(k -> k.equals("name") || k.endsWith("_fk_id") || k.equals("hod_name"));
                        o.action = "update"; o.message = "Will change: " + String.join(", ", changed);
                    }
                }
            } catch (ApiException e) {
                o.action = "reject"; o.message = e.getMessage(); o.cols = null;
            }
            outs.add(o);
        }
        if (outs.isEmpty()) throw fail(400, "The file has no data rows.");

        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String a : new String[]{"add", "update", "unchanged", "reject"}) counts.put(a, 0);
        for (Outcome o : outs) counts.merge(o.action, 1, Integer::sum);

        List<Map<String, Object>> credentials = new ArrayList<>();
        if (confirm) {
            c.setAutoCommit(false);
            try {
                for (Outcome o : outs) {
                    if (o.action.equals("add")) {
                        String temp = UserOps.tempPassword();
                        UserOps.insertUser(c, o.cols, o.roles, temp, p.employeeCode());
                        credentials.add(map("employeeCode", o.code, "loginId", o.loginId, "tempPassword", temp));
                    } else if (o.action.equals("update")) {
                        UserOps.applyUpdate(c, o.userId, o.cols, p.employeeCode(), null);
                    }
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
        List<Map<String, Object>> view = new ArrayList<>();
        for (Outcome o : outs) view.add(o.view());
        return map("confirmed", confirm, "counts", counts, "total", outs.size(), "rows", view, "credentials", credentials);
    }

    // ------------------------------------------------------------------ read-only reports

    private Object duplicates(Connection c, HttpServletRequest request, HttpServletResponse response) throws SQLException, IOException {
        List<Map<String, Object>> rows = rows(c, "SELECT u.emp_code AS employeeCode, COUNT(*) AS records, SUM(CASE WHEN COALESCE(u.user_status, 0) = 0 THEN 1 ELSE 0 END) AS activeRecords, "
                + "GROUP_CONCAT(u.user_pk_id ORDER BY u.user_pk_id SEPARATOR ' ') AS ids, GROUP_CONCAT(DISTINCT u.user_id ORDER BY u.user_pk_id SEPARATOR ' ; ') AS loginIds, "
                + "GROUP_CONCAT(DISTINCT " + Scope.nameExpr("u") + " ORDER BY u.user_pk_id SEPARATOR ' ; ') AS names "
                + "FROM user u WHERE u.is_deleted = 0 AND u.emp_code IS NOT NULL AND TRIM(u.emp_code) <> '' GROUP BY u.emp_code HAVING COUNT(*) > 1 ORDER BY COUNT(*) DESC, u.emp_code");
        if ("csv".equals(param(request, "format"))) {
            StringBuilder sb = new StringBuilder(line(Arrays.asList("employee_code", "records", "active_records", "user_ids", "login_ids", "names")));
            for (Map<String, Object> r : rows) sb.append(line(Arrays.asList(r.get("employeeCode"), r.get("records"), r.get("activeRecords"), r.get("ids"), r.get("loginIds"), r.get("names"))));
            csv(response, "duplicate-employee-codes.csv", sb.toString());
            return null;
        }
        int withMultipleActive = 0;
        for (Map<String, Object> r : rows) if (((Number) r.get("activeRecords")).intValue() > 1) withMultipleActive++;
        return map("duplicateCodes", rows.size(), "withMoreThanOneActiveRecord", withMultipleActive, "readOnly", true, "rows", rows);
    }

    private Object emailPreview(Connection c) throws SQLException {
        String missing = "(email IS NULL OR TRIM(email) = '')";
        String placeholder = "(email IS NOT NULL AND TRIM(email) <> '' AND NOT (email REGEXP " + VALID_EMAIL_SQL + "))";
        String loginIsEmail = "(user_id REGEXP " + VALID_EMAIL_SQL + ")";
        String live = " FROM user WHERE is_deleted = 0";
        int total = count(c, "SELECT COUNT(*)" + live);
        int nullEmail = count(c, "SELECT COUNT(*)" + live + " AND " + missing);
        int ph = count(c, "SELECT COUNT(*)" + live + " AND " + placeholder);
        int nullFix = count(c, "SELECT COUNT(*)" + live + " AND " + missing + " AND " + loginIsEmail);
        int phFix = count(c, "SELECT COUNT(*)" + live + " AND " + placeholder + " AND " + loginIsEmail);
        String cols = "SELECT emp_code AS employeeCode, user_id AS loginId, email AS currentEmail, user_id AS proposedEmail";
        List<Map<String, Object>> sampleNull = rows(c, cols + live + " AND " + missing + " AND " + loginIsEmail + " ORDER BY user_pk_id LIMIT 20");
        List<Map<String, Object>> samplePh = rows(c, cols + live + " AND " + placeholder + " AND " + loginIsEmail + " ORDER BY user_pk_id LIMIT 20");
        return map("readOnly", true, "totalUsers", total, "noUsableEmail", nullEmail + ph, "emailNull", nullEmail, "emailPlaceholder", ph,
                "nullWithLoginEmail", nullFix, "placeholderWithLoginEmail", phFix, "wouldFill", nullFix + phFix, "stillMissingAfterFill", nullEmail + ph - nullFix - phFix,
                "sampleNull", sampleNull, "samplePlaceholder", samplePh,
                "note", "Preview only. Nothing was changed. The UPDATE needs the owner's approval and a backup of the user table.");
    }
}
