package com.jindal.portal.api;

import com.jindal.portal.security.PortalRole;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.mindrot.jbcrypt.BCrypt;

/**
 * Validation and writes for the {@code user} / {@code user_roles} tables, shared by the Manage User edit screen,
 * the Add New form and the CSV import. All SQL is PreparedStatement; column names in dynamic fragments come from
 * constants in this class, never from input. Passwords are never read from input or CSV: new users get a generated
 * temporary password stored as BCrypt; existing passwords are never touched.
 */
public final class UserOps extends ApiServlet {
    private static final long serialVersionUID = 1L;
    private UserOps() { }

    public static final String NAME_RE = "^[\\p{L}][\\p{L}\\p{M} .'\\-]{0,99}$";
    public static final String EMAIL_RE = "^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$";
    private static final String CODE_RE = "^[A-Za-z0-9._\\-]{2,30}$";
    private static final String PHONE_RE = "[0-9+\\- ]{6,20}";
    private static final String LOGIN_RE = "^[^\\s'\"<>]{3,255}$";
    public static final List<String> GENDERS = List.of("Male", "Female", "Other");
    public static final List<String> MARITAL = List.of("Single", "Married", "Widow", "Separate");
    /** Roles that can be given through Add New / CSV. Super Admin is only assigned from the role checkboxes. */
    public static final List<String> GRANTABLE = List.of("USER", "HOD_APPROVER", "HELPDESK");
    private static final String PW_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd-MM-uuuu").withResolverStyle(java.time.format.ResolverStyle.STRICT);

    /** Input value cleaned of a CSV-injection guard quote (the export prefixes cells starting with = + - @ with '). */
    public static String raw(Map<String, String> in, String key) {
        String v = in.get(key);
        if (v == null) return "";
        v = v.trim();
        if (v.length() > 1 && v.charAt(0) == '\'' && "=+-@".indexOf(v.charAt(1)) >= 0) v = v.substring(1);
        return v;
    }

    /** Stored values in the CSV column format; used for export, for "unchanged cell" detection and for the edit screen. */
    public static final String CURRENT_COLS = "u.user_pk_id AS id, u.emp_code AS employee_code, "
            + "COALESCE(NULLIF(TRIM(u.first_name), ''), SUBSTRING_INDEX(TRIM(u.name), ' ', 1)) AS first_name, "
            + "COALESCE(NULLIF(TRIM(u.last_name), ''), CASE WHEN LOCATE(' ', TRIM(u.name)) > 0 THEN TRIM(SUBSTRING(TRIM(u.name), LOCATE(' ', TRIM(u.name)) + 1)) END) AS last_name, "
            + "u.email AS email, u.mobile AS mobile, u.phone AS phone, u.ext_no AS ext_no, u.designation AS designation, u.department AS department, "
            + "u.DOJ AS date_of_joining, u.DOG AS date_of_grade, u.gender AS gender, u.marital_status AS marital_status, u.hod_emailId AS hod_login_id, "
            + "u.user_id AS login_id, u.user_status AS user_status, u.company_fk_id AS company_id, u.location_fk_id AS location_id, u.hod_name AS hod_name";

    public static String tempPassword() {
        StringBuilder sb = new StringBuilder(10);
        for (int i = 0; i < 10; i++) sb.append(PW_ALPHABET.charAt(RANDOM.nextInt(PW_ALPHABET.length())));
        return sb.toString();
    }

    private static String date(String label, String v) {
        if (v.isEmpty()) return null;
        LocalDate d;
        try { d = LocalDate.parse(v, ISO); }
        catch (DateTimeParseException e) {
            try { d = LocalDate.parse(v, DMY); }
            catch (DateTimeParseException e2) { throw fail(400, label + " must be a date as yyyy-mm-dd."); }
        }
        if (d.isAfter(LocalDate.now())) throw fail(400, label + " cannot be in the future.");
        if (d.getYear() < 1950) throw fail(400, label + " is not a valid date.");
        return d.format(ISO);
    }

    private static Map<String, Object> master(Connection c, String table, String idCol, String nameCol, String label, String value) throws SQLException {
        // table / column names are constants of the callers below
        Map<String, Object> m = one(c, "SELECT " + idCol + " AS id, " + nameCol + " AS name FROM " + table + " WHERE LOWER(TRIM(" + nameCol + ")) = LOWER(?) AND COALESCE(is_deleted, 0) = 0 ORDER BY " + idCol + " LIMIT 1", value);
        if (m == null) throw fail(400, label + " \"" + value + "\" is not in the master list. Pick one from the list.");
        return m;
    }

    /** Roles of the Add New screen: all four, Super Admin included (DB names ROLE_USER, ROLE_SUPERADMIN, ROLE_HOD_APPROVER, ROLE_HELPDESK). */
    public static final List<String> ADD_ROLES = List.of("USER", "USER_ADMIN", "HOD_APPROVER", "HELPDESK");

    /** Parses the role names of an input (comma or | separated) against {@link #GRANTABLE} (CSV import). */
    public static Set<String> roleSet(String v) { return roleSet(v, GRANTABLE); }

    /** Same, against the given allowed list. "ROLE_SUPERADMIN" is accepted as USER_ADMIN. */
    public static Set<String> roleSet(String v, List<String> allowed) {
        Set<String> out = new LinkedHashSet<>();
        for (String r : v.split("[,|;]")) {
            r = r.trim().toUpperCase().replace("ROLE_", "");
            if ("SUPERADMIN".equals(r)) r = "USER_ADMIN";
            if (r.isEmpty()) continue;
            if (!allowed.contains(r)) throw fail(400, "Role \"" + r + "\" is not allowed here. Allowed: " + String.join(", ", allowed) + ".");
            out.add(r);
        }
        return out;
    }

    /**
     * Validates one record. {@code current} is null for a new user; for an update it holds the stored values (CSV
     * export format) so an unchanged cell is neither validated nor written. {@code blankClears}: edit screen (a blank
     * optional field clears it) versus CSV (a blank cell means "leave as is").
     * Returns column -> value for the write; "roles" -> Set<String> when given for a new user.
     */
    public static Map<String, Object> clean(Connection c, Map<String, String> in, Map<String, Object> current, boolean blankClears) throws SQLException {
        boolean add = current == null;
        Map<String, Object> out = new LinkedHashMap<>();
        String[] keys = {"first_name", "last_name", "email", "mobile", "phone", "ext_no", "designation", "department", "date_of_joining", "date_of_grade", "gender", "marital_status", "hod_login_id", "company_id", "location_id"};
        Map<String, String> v = new LinkedHashMap<>();
        for (String k : keys) {
            if (!add && !in.containsKey(k)) { v.put(k, null); continue; }   // field not sent: leave as is
            String val = raw(in, k);
            if (!add) {
                Object cur = current.get(k);
                String curS = cur == null ? "" : String.valueOf(cur).trim();
                if (val.isEmpty() && !blankClears) val = curS;      // CSV: blank = unchanged
                if (val.equals(curS)) val = null;                    // unchanged: skip
            }
            v.put(k, val);
        }
        String code = raw(in, "employee_code");
        if (add) {
            if (!code.matches(CODE_RE)) throw fail(400, "Employee code is required (2-30 letters, digits, dot, dash or underscore).");
        }
        String first = v.get("first_name"), last = v.get("last_name");
        if (add && (first == null || first.isEmpty())) throw fail(400, "First name is required.");
        if (add && (last == null || last.isEmpty())) throw fail(400, "Last name is required.");
        if (first != null) { if (first.isEmpty() || !first.matches(NAME_RE)) throw fail(400, "First name may contain letters, spaces, dots, apostrophes and hyphens."); out.put("first_name", first); }
        if (last != null) { if (!last.isEmpty() && !last.matches(NAME_RE)) throw fail(400, "Last name may contain letters, spaces, dots, apostrophes and hyphens."); out.put("last_name", last.isEmpty() ? null : last); }
        if (first != null || last != null) {
            String f = first != null ? first : String.valueOf(current.get("first_name") == null ? "" : current.get("first_name"));
            String l = last != null ? last : String.valueOf(current.get("last_name") == null ? "" : current.get("last_name"));
            out.put("name", (f + " " + l).trim());
        }
        String email = v.get("email");
        if (email != null) {
            if (!email.isEmpty() && (email.length() > 255 || !email.matches(EMAIL_RE))) throw fail(400, "Enter a valid email address.");
            out.put("email", email.isEmpty() ? null : email);
        }
        String mobile = v.get("mobile");
        if (add && (mobile == null || mobile.isEmpty())) throw fail(400, "Mobile is required.");
        if (mobile != null) {
            if (!mobile.isEmpty() && !mobile.matches(PHONE_RE)) throw fail(400, "Enter a valid mobile number (digits, +, - and spaces, 6-20 characters).");
            out.put("mobile", mobile.isEmpty() ? null : mobile);
        }
        String phone = v.get("phone");
        if (phone != null) {
            if (!phone.isEmpty() && !phone.matches(PHONE_RE)) throw fail(400, "Enter a valid phone number (digits, +, - and spaces, 6-20 characters).");
            out.put("phone", phone.isEmpty() ? null : phone);
        }
        String ext = v.get("ext_no");
        if (ext != null) {
            if (!ext.isEmpty() && !ext.matches("[0-9 \\-]{1,10}")) throw fail(400, "Extension may contain digits only (up to 10).");
            out.put("ext_no", ext.isEmpty() ? null : ext);
        }
        String desg = v.get("designation");
        if (add && (desg == null || desg.isEmpty())) throw fail(400, "Designation is required.");
        if (desg != null) {
            if (desg.isEmpty()) throw fail(400, "Designation is required.");
            Map<String, Object> m = master(c, "designation", "desg_pk_id", "desg_name", "Designation", desg);
            out.put("designation", m.get("name")); out.put("designation_fk_id", String.valueOf(m.get("id")));
        }
        String dept = v.get("department");
        if (add && (dept == null || dept.isEmpty())) throw fail(400, "Department is required.");
        if (dept != null) {
            if (dept.isEmpty()) throw fail(400, "Department is required.");
            Map<String, Object> m = master(c, "department", "dept_pk_id", "dept_name", "Department", dept);
            out.put("department", m.get("name")); out.put("department_fk_id", String.valueOf(m.get("id")));
        }
        String doj = v.get("date_of_joining");
        if (add && (doj == null || doj.isEmpty())) throw fail(400, "Date of joining is required.");
        if (doj != null) out.put("DOJ", date("Date of joining", doj));
        String dog = v.get("date_of_grade");
        if (dog != null) out.put("DOG", date("Date of grade", dog));
        String gender = v.get("gender");
        if (gender != null) {
            if (!gender.isEmpty() && !GENDERS.contains(gender)) throw fail(400, "Gender must be one of " + String.join(", ", GENDERS) + ".");
            out.put("gender", gender.isEmpty() ? null : gender);
        }
        String marital = v.get("marital_status");
        if (marital != null) {
            if (!marital.isEmpty() && !MARITAL.contains(marital)) throw fail(400, "Marital status must be one of " + String.join(", ", MARITAL) + ".");
            out.put("marital_status", marital.isEmpty() ? null : marital);
        }
        String hod = v.get("hod_login_id");
        if (add && (hod == null || hod.isEmpty())) throw fail(400, "HOD login id is required.");
        if (hod != null) {
            if (hod.isEmpty()) { out.put("hod_emailId", null); out.put("hod_name", null); }
            else {
                if (!hod.matches(LOGIN_RE)) throw fail(400, "HOD login id must not contain spaces or quote characters.");
                Map<String, Object> h = findHod(c, hod);
                if (h == null) throw fail(400, "No active employee has the HOD e-mail ID, login id or employee code \"" + hod + "\".");
                out.put("hod_emailId", h.get("loginId")); out.put("hod_name", h.get("name"));
            }
        }
        // Company / location: a chosen id is validated against the master table (Add New and Edit). A blank value leaves the stored one; a new user without one gets the first master row (insertUser).
        String[][] masters = {{"company_id", "company", "company_pk_id", "company_fk_id", "Company"}, {"location_id", "location", "location_pk_id", "location_fk_id", "Location"}};
        for (String[] m : masters) {
            String id = v.get(m[0]);
            if (id == null || id.isEmpty()) continue;
            if (!id.matches("\\d{1,9}") || count(c, "SELECT COUNT(*) FROM " + m[1] + " WHERE " + m[2] + " = ? AND COALESCE(is_Deleted, 0) = 0", Integer.parseInt(id)) != 1) throw fail(400, "Select a valid " + m[4].toLowerCase() + ".");
            out.put(m[3], id);
        }
        // A company typed by hand wins over the list and is kept on this user only (the company list is not changed).
        // shortcut: the typed name sits in user.company_fk_id as text, so it is not a master id; nothing else reads that column.
        String typed = in.get("company_name") == null ? "" : in.get("company_name").trim().replaceAll("\\s+", " ");
        if (!typed.isEmpty()) {
            if (typed.length() > 255) throw fail(400, "Company name must be 255 characters or fewer.");
            Map<String, Object> hit = one(c, "SELECT company_pk_id AS id FROM company WHERE LOWER(TRIM(company_name)) = LOWER(?) AND COALESCE(is_Deleted, 0) = 0 ORDER BY company_pk_id LIMIT 1", typed);
            out.put("company_fk_id", hit != null ? String.valueOf(hit.get("id")) : typed);   // a listed name keeps its master id
        }
        if (add) out.put("employee_code", code);
        return out;
    }

    /** Dynamic UPDATE from cleaned columns (keys are constants from {@link #clean}). Returns rows changed. */
    public static int applyUpdate(Connection c, int userId, Map<String, Object> cols, String by, Integer status) throws SQLException {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("UPDATE user SET ");
        for (Map.Entry<String, Object> e : cols.entrySet()) {
            if (e.getKey().equals("employee_code")) continue;
            sql.append(e.getKey()).append(" = ?, "); params.add(e.getValue());
        }
        if (status != null) { sql.append("user_status = ?, "); params.add(status); }
        sql.append("modify_by = ?, modify_date = NOW() WHERE user_pk_id = ? AND is_deleted = 0");
        params.add(by); params.add(userId);
        return update(c, sql.toString(), params.toArray());
    }

    /** Rejects a new user whose employee code or login id (email, else employee code) is already used by a live record. */
    public static void checkNew(Connection c, Map<String, Object> cols) throws SQLException {
        String code = (String) cols.get("employee_code");
        String email = (String) cols.get("email");
        String loginId = email != null ? email : code;
        if (count(c, "SELECT COUNT(*) FROM user WHERE is_deleted = 0 AND emp_code = ?", code) > 0) throw fail(409, "Employee code " + code + " already exists.");
        if (count(c, "SELECT COUNT(*) FROM user WHERE is_deleted = 0 AND LOWER(user_id) = LOWER(?)", loginId) > 0) throw fail(409, "Login id " + loginId + " is already used by another employee.");
    }

    /** The active employee a HOD key points to: matched by login id, employee code or e-mail (any case); returns {loginId, name} or null. */
    public static Map<String, Object> findHod(Connection c, String key) throws SQLException {
        return one(c, "SELECT h.user_id AS loginId, " + Scope.nameExpr("h") + " AS name FROM user h WHERE h.is_deleted = 0 AND COALESCE(h.user_status, 0) = 0 AND h.user_id IS NOT NULL AND h.user_id <> '' "
                + "AND (LOWER(h.user_id) = LOWER(?) OR h.emp_code = ? OR LOWER(h.email) = LOWER(?)) ORDER BY (LOWER(h.user_id) = LOWER(?)) DESC, h.user_pk_id DESC LIMIT 1", key, key, key, key);
    }

    /** Inserts the user and role rows in the caller's transaction. Returns the new id. Temp password is returned by the caller. */
    public static int insertUser(Connection c, Map<String, Object> cols, Set<String> roles, String tempPassword, String by) throws SQLException {
        checkNew(c, cols);
        String code = (String) cols.get("employee_code");
        String email = (String) cols.get("email");
        String loginId = email != null ? email : code;
        Map<String, Object> company = one(c, "SELECT company_pk_id AS id FROM company WHERE COALESCE(is_Deleted, 0) = 0 ORDER BY company_pk_id LIMIT 1");
        Map<String, Object> location = one(c, "SELECT location_pk_id AS id FROM location WHERE COALESCE(is_Deleted, 0) = 0 ORDER BY location_pk_id LIMIT 1");
        String hash = BCrypt.hashpw(tempPassword, BCrypt.gensalt(10));
        int id = insert(c, "INSERT INTO user (emp_code, user_id, password, name, first_name, last_name, email, mobile, phone, ext_no, designation, designation_fk_id, department, department_fk_id, "
                + "DOJ, DOG, gender, marital_status, hod_emailId, hod_name, company_fk_id, location_fk_id, user_status, is_deleted, created_by, created_date) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,0,?,NOW())",
                code, loginId, hash, cols.get("name"), cols.get("first_name"), cols.get("last_name"), email, cols.get("mobile"), cols.get("phone"), cols.get("ext_no"),
                cols.get("designation"), cols.get("designation_fk_id"), cols.get("department"), cols.get("department_fk_id"), cols.get("DOJ"), cols.get("DOG"),
                cols.get("gender"), cols.get("marital_status"), cols.get("hod_emailId"), cols.get("hod_name"),
                cols.containsKey("company_fk_id") ? cols.get("company_fk_id") : company == null ? null : String.valueOf(company.get("id")),
                cols.containsKey("location_fk_id") ? cols.get("location_fk_id") : location == null ? null : String.valueOf(location.get("id")), by);
        if (id < 1) throw new SQLException("User insert returned no key");
        update(c, "UPDATE user SET must_change_password = 1 WHERE user_pk_id = ?", id);
        for (String r : roles) {
            int n = update(c, "INSERT INTO user_roles (role_fk_id, user_fk_id) SELECT CAST(r.role_pk_id AS CHAR), CAST(? AS CHAR) FROM role r WHERE r.role_name = ?", id, PortalRole.valueOf(r).databaseName());
            if (n != 1) throw new SQLException("Role " + r + " is missing from the role table");
        }
        // A newly added employee must be able to ask for a quarter: join the quarter list, but only when the list is in use (an empty list
        // means "no restriction", and a first row would switch the restriction on for everybody).
        if (roles.contains("USER")) {
            try {
                update(c, "INSERT INTO quarter_access (emp_code, added_date) SELECT ?, NOW() FROM DUAL WHERE EXISTS (SELECT 1 FROM quarter_access) "
                        + "AND NOT EXISTS (SELECT 1 FROM quarter_access WHERE emp_code = ?)", code, code);
            } catch (SQLException e) {
                if (!"42S02".equals(e.getSQLState())) throw e;   // table not created yet: no restriction, nothing to add
            }
        }
        return id;
    }

    /** Makes the user's role set equal to {@code wanted} (enum names) in the caller's transaction. */
    public static void syncRoles(Connection c, int userId, Set<PortalRole> wanted) throws SQLException {
        for (PortalRole role : PortalRole.values()) {
            if (wanted.contains(role)) {
                update(c, "INSERT INTO user_roles (role_fk_id, user_fk_id) SELECT CAST(r.role_pk_id AS CHAR), CAST(? AS CHAR) FROM role r WHERE r.role_name = ? "
                        + "AND NOT EXISTS (SELECT 1 FROM user_roles ur WHERE ur.role_fk_id = CAST(r.role_pk_id AS CHAR) AND ur.user_fk_id = CAST(? AS CHAR))", userId, role.databaseName(), userId);
            } else {
                update(c, "DELETE ur FROM user_roles ur JOIN role r ON ur.role_fk_id = CAST(r.role_pk_id AS CHAR) WHERE ur.user_fk_id = CAST(? AS CHAR) AND r.role_name = ?", userId, role.databaseName());
            }
        }
    }
}
