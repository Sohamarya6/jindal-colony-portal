package com.jindal.portal.security;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Server-side identity of the signed-in employee. Built by the authorization
 * filter from the authenticated session's employee code only; nothing here is
 * ever taken from client input.
 */
public final class Principal {
    public static final String ATTRIBUTE = "portalPrincipal";

    private final String employeeCode;
    private final int userId;
    private final String email;
    private final String name;
    private final String department;
    private final String designation;
    private final Set<PortalRole> roles;
    private final Set<Integer> helpdeskCategories;
    private final Set<Integer> helpdeskTasks;

    private Principal(String employeeCode, int userId, String email, String name, String department,
            String designation, Set<PortalRole> roles, Set<Integer> helpdeskCategories, Set<Integer> helpdeskTasks) {
        this.employeeCode = employeeCode;
        this.userId = userId;
        this.email = email;
        this.name = name;
        this.department = department;
        this.designation = designation;
        this.roles = Collections.unmodifiableSet(roles);
        this.helpdeskCategories = Collections.unmodifiableSet(helpdeskCategories);
        this.helpdeskTasks = Collections.unmodifiableSet(helpdeskTasks);
    }

    /** Helpdesk task ids from common_constant (type TYPE). */
    public static final int TASK_ASSIGN = 12;
    public static final int TASK_CHANGE_STATUS = 13;
    public static final int TASK_CLOSE = 15;

    public static Principal load(Connection connection, String employeeCode, Set<PortalRole> roles) throws SQLException {
        String sql = "SELECT user_pk_id, email, COALESCE(NULLIF(TRIM(CONCAT_WS(' ', first_name, last_name)), ''), NULLIF(TRIM(name), '')) AS full_name, "
                + "department, designation, user_id FROM user WHERE emp_code = ? AND is_deleted = 0 ORDER BY user_pk_id DESC LIMIT 1";
        int userId = 0;
        String email = null, name = null, department = null, designation = null, loginId = null;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, employeeCode);
            try (ResultSet rs = statement.executeQuery()) {
                if (rs.next()) {
                    userId = rs.getInt(1);
                    email = blankToNull(rs.getString(2));
                    name = blankToNull(rs.getString(3));
                    department = blankToNull(rs.getString(4));
                    designation = blankToNull(rs.getString(5));
                    loginId = blankToNull(rs.getString(6));
                }
            }
        }
        Set<Integer> categories = new LinkedHashSet<>();
        Set<Integer> tasks = new LinkedHashSet<>();
        if (roles.contains(PortalRole.HELPDESK) && userId > 0) {
            ids(connection, "SELECT asset_category_fk_id FROM helpdesk_cat_mapper WHERE user_fk_id = ?", userId, categories);
            ids(connection, "SELECT task_fk_id FROM helpdesk_task WHERE user_fk_id = ?", userId, tasks);
        }
        Principal principal = new Principal(employeeCode, userId, email, name, department, designation, roles, categories, tasks);
        principal.loginId = loginId;
        return principal;
    }

    /**
     * The HOD's login id ({@code user.user_id}). The original application matched a request's {@code hod_name}
     * and an employee's {@code hod_emailId} against the HOD's {@code user.username} (column {@code user_id}),
     * not against {@code user.email} (approver-dashboard.jsp: {@code item.hodName==uName}, uName = user.username).
     */
    private String loginId;
    public String hodKey() { return loginId; }

    private static void ids(Connection connection, String sql, int userId, Set<Integer> target) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    int value = rs.getInt(1);
                    if (!rs.wasNull()) target.add(value);
                }
            }
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }

    public String employeeCode() { return employeeCode; }
    public int userId() { return userId; }
    public String email() { return email; }
    public String name() { return name; }
    public String displayName() { return name != null ? name : employeeCode; }
    public String department() { return department; }
    public String designation() { return designation; }
    public Set<PortalRole> roles() { return roles; }
    public Set<Integer> helpdeskCategories() { return helpdeskCategories; }
    public boolean has(PortalRole role) { return roles.contains(role); }
    public boolean isAdmin() { return roles.contains(PortalRole.USER_ADMIN); }
    /** HOD scope is resolved through the HOD's login id (user.user_id) recorded on requests and employee profiles. */
    public boolean isHod() { return roles.contains(PortalRole.HOD_APPROVER) && loginId != null; }
    public boolean isHelpdesk() { return roles.contains(PortalRole.HELPDESK) && !helpdeskCategories.isEmpty(); }
    public boolean isEmployee() { return roles.contains(PortalRole.USER); }
    public boolean helpdeskCan(int task) { return roles.contains(PortalRole.HELPDESK) && helpdeskTasks.contains(task); }

    public String primaryRoleLabel() {
        if (isAdmin()) return "Super Admin";
        if (roles.contains(PortalRole.HELPDESK)) return "Helpdesk";
        if (roles.contains(PortalRole.HOD_APPROVER)) return "HOD Approver";
        return "Employee";
    }
}
