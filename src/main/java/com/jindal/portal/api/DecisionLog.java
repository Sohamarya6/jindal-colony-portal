package com.jindal.portal.api;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * The HOD decision log: three nullable columns of {@code accom_request} ({@code hod_decision_reason}, {@code hod_decided_by},
 * {@code hod_decided_date}) added by {@code sql/2026-11-04-hod-decision-log.sql}. The portal checks for them once, so a WAR
 * deployed before the script has been run keeps working: approvals still go through, but rejections (which need the reason
 * column) answer 409 and "My decisions" explains what is missing.
 */
public final class DecisionLog {
    private static volatile boolean ready;
    private static volatile long checkedAt;

    private DecisionLog() { }

    public static boolean ready(Connection c) throws SQLException {
        if (ready) return true;
        long now = System.currentTimeMillis();
        if (now - checkedAt < 30_000) return false;
        checkedAt = now;
        ready = ApiServlet.count(c, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'accom_request' "
                + "AND COLUMN_NAME IN ('hod_decision_reason', 'hod_decided_by', 'hod_decided_date')") == 3;
        return ready;
    }
}
