package com.jindal.portal.api;

import com.jindal.portal.security.Principal;
import java.util.ArrayList;
import java.util.List;

/**
 * Server-side data scope for request registers.
 *
 * <ul>
 *   <li>{@code all} – Super Admin (ROLE_SUPERADMIN): every non-deleted record.</li>
 *   <li>{@code category} – Helpdesk: complaints whose asset category is mapped to the
 *       helpdesk user in {@code helpdesk_cat_mapper}.</li>
 *   <li>{@code team} – HOD Approver: records whose {@code hod_name} is the HOD's email, or whose
 *       employee profile lists the HOD's email in {@code user.hod_emailId}.</li>
 *   <li>{@code mine} – Employee (ROLE_USER): records whose {@code emp_code} is the signed-in employee.</li>
 * </ul>
 * The requested view is only a preference; it is honoured only when the principal holds it.
 */
public final class Scope {
    public final String view;
    public final String sql;
    public final List<Object> params;

    private Scope(String view, String sql, List<Object> params) {
        this.view = view;
        this.sql = sql;
        this.params = params;
    }

    /** Views the principal may use for a request register; first entry is the default. */
    public static List<String> views(Principal p, boolean complaintRegister) {
        List<String> views = new ArrayList<>();
        if (p.isAdmin()) views.add("all");
        if (complaintRegister && p.isHelpdesk()) views.add("category");
        if (p.isHod()) views.add("team");
        if (p.isEmployee()) views.add("mine");
        return views;
    }

    /**
     * @param alias table alias of the request table
     * @param hodColumn column holding the HOD email on the request, or null when the table has none
     */
    public static Scope resolve(Principal p, String requested, String alias, String hodColumn, boolean complaintRegister) {
        List<String> allowed = views(p, complaintRegister);
        if (allowed.isEmpty()) throw ApiServlet.fail(403, "Your role has no access to this register.");
        String view = allowed.contains(requested) ? requested : allowed.get(0);
        List<Object> params = new ArrayList<>();
        String sql;
        switch (view) {
            case "all":
                sql = "";
                break;
            case "category":
                sql = " AND " + alias + ".asset_category_fk_id IN (" + ApiServlet.placeholders(p.helpdeskCategories().size()) + ")";
                params.addAll(p.helpdeskCategories());
                break;
            case "team":
                // IN, not a correlated EXISTS: MySQL first lists the HOD's team, then fetches their rows by the emp_code
                // index, instead of probing user once per request row (same result, 2-3x faster on complaints).
                String teamByProfile = alias + ".emp_code IN (SELECT hu.emp_code FROM user hu WHERE hu.is_deleted = 0 AND hu.hod_emailId = ?)";
                if (hodColumn != null) {
                    sql = " AND (" + alias + "." + hodColumn + " = ? OR " + teamByProfile + ")";
                    params.add(p.hodKey());
                } else {
                    sql = " AND " + teamByProfile;
                }
                params.add(p.hodKey());
                break;
            default:
                sql = " AND " + alias + ".emp_code = ?";
                params.add(p.employeeCode());
        }
        return new Scope(view, sql, params);
    }

    /** Joins exactly one live user row for an employee code. CONVERT keeps the latin1 user.emp_code index usable when the source column is utf8 (complaint). */
    public static String userJoin(String userAlias, String empCodeExpr) {
        return " LEFT JOIN user " + userAlias + " ON " + userAlias + ".user_pk_id = (SELECT MAX(x.user_pk_id) FROM user x WHERE x.emp_code = CONVERT("
                + empCodeExpr + " USING latin1) AND x.is_deleted = 0)";
    }

    public static String nameExpr(String userAlias) {
        return "COALESCE(NULLIF(TRIM(CONCAT_WS(' ', " + userAlias + ".first_name, " + userAlias + ".last_name)), ''), NULLIF(TRIM(" + userAlias + ".name), ''))";
    }
}
