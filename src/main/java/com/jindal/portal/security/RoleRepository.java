package com.jindal.portal.security;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.EnumSet;
import java.util.Set;

public final class RoleRepository {
    private RoleRepository() { }

    public static Set<PortalRole> findRoles(Connection connection, String employeeCode) throws SQLException {
        Set<PortalRole> roles = EnumSet.noneOf(PortalRole.class);
        String sql = "SELECT r.role_name FROM user u "
                + "JOIN user_roles ur ON ur.user_fk_id = CAST(u.user_pk_id AS CHAR) "
                + "JOIN role r ON r.role_pk_id = CAST(ur.role_fk_id AS UNSIGNED) "
                + "WHERE u.emp_code = ? AND u.is_deleted = 0 AND COALESCE(u.user_status, 0) = 0";   // deactivated users have no portal access
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, employeeCode);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    PortalRole role = PortalRole.fromDatabaseName(result.getString(1));
                    if (role != null) {
                        roles.add(role);
                    }
                }
            }
        }
        return roles;
    }
}
