package com.jindal.portal.api;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

/**
 * Whether an employee currently holds a quarter. In the original application {@code accommodation_allotment.is_allocated = 0}
 * marks an allotment that is in force (1 = vacated); this is the rule behind the "new employee" / "employee with a quarter" views.
 */
public final class Allotments {
    private Allotments() { }

    /** The employee's current allotment (newest row in force) with its place names, or null when there is none. */
    public static Map<String, Object> current(Connection c, String employeeCode) throws SQLException {
        return ApiServlet.one(c, "SELECT a.allotment_pk_id AS id, a.booking_date AS bookingDate, f.flat_name AS flat, t.tower_name AS tower, fl.floor_name AS floor, "
                + "sa.sub_accommodation_name AS subAccommodation FROM accommodation_allotment a LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id "
                + "LEFT JOIN tower t ON t.tower_pk_id = a.tower_fk_id LEFT JOIN floor fl ON fl.floor_pk_id = a.floo_fk_id "
                + "LEFT JOIN sub_accommodation sa ON sa.sub_accommodation_pk_id = a.sub_accommodation_fk_id "
                + "WHERE a.emp_code = ? AND COALESCE(a.is_deleted, 0) = 0 AND COALESCE(a.is_allocated, 0) = 0 ORDER BY a.allotment_pk_id DESC LIMIT 1", employeeCode);
    }

    /** True when the employee ever held a quarter (current or vacated): such an employee can still report problems, which stay on record. */
    public static boolean everHeld(Connection c, String employeeCode) throws SQLException {
        return ApiServlet.one(c, "SELECT 1 AS x FROM accommodation_allotment WHERE emp_code = ? AND COALESCE(is_deleted, 0) = 0 LIMIT 1", employeeCode) != null;
    }

    public static boolean active(Connection c, String employeeCode) throws SQLException {
        return current(c, employeeCode) != null;
    }
}
