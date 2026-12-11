package com.jindal.portal.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** Who may use the quarter section: when table quarter_access has rows, only those employee codes; empty table = no restriction. */
public final class QuarterAccess {
    private QuarterAccess() { }

    public static boolean allowed(Connection c, String empCode) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT COUNT(*), SUM(emp_code = ?) FROM quarter_access")) {
            s.setString(1, empCode == null ? "" : empCode.trim());
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return rs.getLong(1) == 0 || rs.getLong(2) > 0;
            }
        } catch (SQLException e) {
            if ("42S02".equals(e.getSQLState())) return true;   // table not created yet: no restriction
            throw e;
        }
    }
}
