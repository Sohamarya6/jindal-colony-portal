package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Super Admin / Helpdesk: {@code GET /api/export?type=...} downloads a register as CSV (opens in Excel), the counterpart of the old portal's
 * separate Excel download screens. Passwords and other secrets are never included.
 */
@WebServlet(name = "ExportServlet", urlPatterns = "/api/export")
public class ExportServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;
    private static final Map<String, String> SQL = new LinkedHashMap<>();
    static {
        SQL.put("users", "SELECT u.emp_code AS `Employee Code`, u.name AS `Name`, u.email AS `Email`, u.mobile AS `Mobile`, u.department AS `Department`, u.designation AS `Designation`, "
                + "u.hod_name AS `HOD Name`, u.hod_emailId AS `HOD Email`, u.DOJ AS `Date Of Joining`, CASE WHEN u.user_status = 0 THEN 'Active' ELSE 'Inactive' END AS `Status`, x.roles AS `Roles` "
                + "FROM user u LEFT JOIN (SELECT ur.user_fk_id AS uid, GROUP_CONCAT(r.role_name ORDER BY r.role_name SEPARATOR ';') AS roles FROM user_roles ur JOIN role r ON ur.role_fk_id = CAST(r.role_pk_id AS CHAR) GROUP BY ur.user_fk_id) x ON x.uid = CAST(u.user_pk_id AS CHAR) "
                + "WHERE COALESCE(u.is_deleted, 0) = 0 ORDER BY u.emp_code");
        SQL.put("companies", "SELECT company_name AS `Name`, company_desc AS `Description` FROM company WHERE COALESCE(is_Deleted, 0) = 0 ORDER BY company_name");
        SQL.put("locations", "SELECT location_name AS `Name`, location_desc AS `Description` FROM location WHERE COALESCE(is_Deleted, 0) = 0 ORDER BY location_name");
        SQL.put("departments", "SELECT dept_name AS `Name` FROM department WHERE COALESCE(is_deleted, 0) = 0 ORDER BY dept_name");
        SQL.put("designations", "SELECT desg_name AS `Name` FROM designation WHERE COALESCE(is_deleted, 0) = 0 ORDER BY desg_name");
        SQL.put("engineers", "SELECT engineer_name AS `Name`, engineer_dept AS `Department`, engineer_desg AS `Designation`, engineer_loc AS `Location`, engineer_comp AS `Company`, engineer_email AS `Email`, engineer_contact AS `Contact` "
                + "FROM engineer WHERE COALESCE(is_Deleted, 0) = 0 ORDER BY engineer_name");
        SQL.put("engineer-categories", "SELECT ac.asset_category_name AS `Category`, s.enggSubCategory_name AS `Sub Category`, s.enggSubCategory_desc AS `Description`, "
                + "(SELECT common_constant_name FROM common_constant WHERE common_constant_id = s.priority) AS `Priority`, s.slg AS `SLG (hours)` "
                + "FROM enggsubcategory s LEFT JOIN asset_category ac ON ac.asset_category_pk_id = s.assetCategory_fk_id WHERE COALESCE(s.is_Deleted, 0) = 0 ORDER BY ac.asset_category_name, s.enggSubCategory_name");
        SQL.put("asset-categories", "SELECT asset_category_name AS `Name`, description AS `Description` FROM asset_category WHERE COALESCE(is_deleted, 0) = 0 ORDER BY asset_category_name");
        SQL.put("assets", "SELECT a.asset_code AS `Asset Code`, a.asset_name AS `Asset Name`, a.description AS `Description`, a.asset_UnitType AS `Unit Type` FROM asset a WHERE COALESCE(a.is_deleted, 0) = 0 ORDER BY a.asset_code");
        SQL.put("towers", "SELECT tower_name AS `Tower` FROM tower WHERE COALESCE(isDeleted, 0) = 0 ORDER BY tower_name");
        SQL.put("floors", "SELECT floor_name AS `Floor` FROM floor WHERE COALESCE(isDeleted, 0) = 0 ORDER BY floor_name");
        SQL.put("flats", "SELECT t.tower_name AS `Tower`, fl.floor_name AS `Floor`, f.flat_name AS `Flat`, CASE WHEN f.isBooked = 1 THEN 'Booked' ELSE 'Vacant' END AS `Status`, f.rent AS `Rent`, f.description AS `Note` "
                + "FROM flat f LEFT JOIN floor_flat_map ffm ON ffm.flat_fk_id = CAST(f.flat_pk_id AS CHAR) LEFT JOIN floor fl ON CAST(fl.floor_pk_id AS CHAR) = ffm.floor_fk_id "
                + "LEFT JOIN tower_floor_map tfm ON tfm.floor_fk_id = CAST(fl.floor_pk_id AS CHAR) LEFT JOIN tower t ON CAST(t.tower_pk_id AS CHAR) = tfm.tower_fk_id WHERE COALESCE(f.isDeleted, 0) = 0 ORDER BY t.tower_name, fl.floor_name, f.flat_name");
        SQL.put("allotments", "SELECT a.emp_code AS `Employee Code`, f.flat_name AS `Flat`, a.booking_date AS `Booking Date`, a.vacant_date AS `Vacant Date`, CASE WHEN COALESCE(a.is_allocated, 0) = 0 THEN 'Allotted' ELSE 'Vacated' END AS `Status` "
                + "FROM accommodation_allotment a LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id WHERE COALESCE(a.is_deleted, 0) = 0 ORDER BY a.allotment_pk_id");
        SQL.put("requests", "SELECT CONCAT('REQ', accom_req_pk_id) AS `Request`, emp_code AS `Employee Code`, req_date AS `Date`, types_of_quater AS `Quarter Type`, hod_name AS `HOD`, status AS `Status Code`, reason AS `Reason` "
                + "FROM accom_request WHERE COALESCE(isDeleted, 0) = 0 ORDER BY accom_req_pk_id");
        SQL.put("shifts", "SELECT CONCAT('SHIFT', shift_req_pk_id) AS `Request`, emp_code AS `Employee Code`, shift_req_date AS `Date`, quarter_no AS `Current Quarter`, hod_name AS `HOD`, status AS `Status Code`, reason_for_change AS `Reason` "
                + "FROM shift_request WHERE COALESCE(isDeleted, 0) = 0 ORDER BY shift_req_pk_id");
        SQL.put("complaints", "SELECT CONCAT('CMP', complaint_pk_id) AS `Complaint`, emp_code AS `Employee Code`, complaint_date AS `Date`, remark AS `Remark`, status AS `Status Code`, complaint_solved_date AS `Solved Date` "
                + "FROM complaint WHERE COALESCE(isDeleted, 0) = 0 ORDER BY complaint_pk_id");
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            if (!p.isAdmin() && !p.has(com.jindal.portal.security.PortalRole.HELPDESK)) throw fail(403, "Super Admin or Helpdesk access is required.");
            String type = param(request, "type"), sql = SQL.get(type);
            if (sql == null) throw fail(400, "type must be one of: " + String.join(", ", SQL.keySet()));
            if (!p.isAdmin() && !List.of("engineers", "complaints", "engineer-categories", "assets", "asset-categories").contains(type)) throw fail(403, "Only the Super Admin can download this list.");
            UserAdminServlet.csv(response, type + ".csv", toCsv(c, sql));
            return null;
        });
    }

    private static String toCsv(Connection c, String sql) throws SQLException {
        StringBuilder sb = new StringBuilder();
        List<Map<String, Object>> rows = rows(c, sql);
        if (rows.isEmpty()) return "No data\r\n";
        sb.append(String.join(",", rows.get(0).keySet().stream().map(ExportServlet::cell).toArray(String[]::new))).append("\r\n");
        for (Map<String, Object> r : rows) sb.append(String.join(",", r.values().stream().map(v -> cell(v == null ? "" : v.toString())).toArray(String[]::new))).append("\r\n");
        return sb.toString();
    }

    /** CSV cell; a leading = + - @ is neutralised so Excel does not run it as a formula. */
    private static String cell(String v) {
        if (!v.isEmpty() && "=+-@\t\r".indexOf(v.charAt(0)) >= 0 && !v.matches("-?\\d+([.,]\\d+)?")) v = "'" + v;
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }
}
