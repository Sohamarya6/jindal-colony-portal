package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import com.jindal.portal.api.UserOps;
import com.jindal.portal.security.Principal;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Quarter allotment (Book) and release (Vacate), Super Admin only.
 *
 * <p>Business rules are those of the original application
 * ({@code AccommodationServiceImpl.bookAccommodation} / {@code vacantFlat}, {@code AccommodationDAOImpl}):
 * <ul>
 *   <li><b>Book</b>: a Final Approved (5) accommodation or shifting request receives a flat chosen from its
 *       accommodation &rarr; sub-accommodation &rarr; tower &rarr; floor &rarr; flat placement. One
 *       {@code accommodation_allotment} row is inserted ({@code booked_by} = signed-in admin, {@code is_allocated = 0}
 *       = in force, {@code user_fk_id} left NULL as in every existing row), the request gets
 *       {@code flat_fk_id} and status 8 Alloted, and {@code flat.isBooked = 1}. No e-mail is sent.</li>
 *   <li><b>Vacate</b>: the allotment gets {@code is_allocated = 1} and {@code vacant_date}, the linked
 *       request moves from 8 to 10 (Temporary / Vacant) or 11 (Permanent Vacant), and the flat is released
 *       ({@code isBooked = 0}).</li>
 * </ul>
 *
 * <p>Consistency: {@code flat} and {@code accommodation_allotment} are InnoDB and are changed in one
 * transaction holding a {@code SELECT ... FOR UPDATE} lock on the flat / allotment row, so two admins cannot
 * book the same flat. {@code accom_request} and {@code shift_request}'s status change is a single guarded
 * statement ({@code WHERE status = expected}) executed last, just before commit; when it matches no row the
 * InnoDB work is rolled back and 409 is returned. {@code accom_request} is MyISAM (original schema), so if the
 * final commit itself fails the request row is put back explicitly.
 */
@javax.servlet.annotation.MultipartConfig(maxFileSize = 2 * 1024 * 1024, maxRequestSize = 3 * 1024 * 1024)
@WebServlet(name = "AllotmentServlet", urlPatterns = {"/api/allotments", "/api/allotments/*"})
public class AllotmentServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;
    static final int FINAL_APPROVED = 5, ALLOTED = 8, VACANT = 10, PERMANENT_VACANT = 11;

    /** Every valid placement path of a flat (maps hold ids as varchar; a few flats map to several floors). */
    static final String PLACEMENT_FROM = " FROM flat f"
            + " JOIN floor_flat_map ffm ON ffm.flat_fk_id = CAST(f.flat_pk_id AS CHAR)"
            + " JOIN floor fl ON fl.floor_pk_id = CAST(ffm.floor_fk_id AS UNSIGNED)"
            + " JOIN tower_floor_map tfm ON tfm.floor_fk_id = CAST(fl.floor_pk_id AS CHAR)"
            + " JOIN tower t ON t.tower_pk_id = CAST(tfm.tower_fk_id AS UNSIGNED)"
            + " JOIN sub_acco_tower_map stm ON stm.tower_fk_id = CAST(t.tower_pk_id AS CHAR)"
            + " JOIN sub_accommodation sa ON sa.sub_accommodation_pk_id = CAST(stm.sub_accommodation_fk_id AS UNSIGNED)"
            + " JOIN acco_sub_acco_map asm ON asm.sub_accommodation_fk_id = CAST(sa.sub_accommodation_pk_id AS CHAR)"
            + " JOIN accommodation acc ON acc.accommodation_pk_id = CAST(asm.accommodation_fk_id AS UNSIGNED)"
            + " WHERE f.isDeleted = 0";

    private static final String IN_FORCE = "(SELECT COUNT(*) FROM accommodation_allotment x"
            + " WHERE x.flat_fk_id = f.flat_pk_id AND COALESCE(x.is_deleted, 0) = 0 AND COALESCE(x.is_allocated, 0) = 0)";
    /** A flat can take one more person if it is free, or if it is Double sharing and holds exactly one (booked flats with no occupant, e.g. under maintenance, stay closed). */
    static final String CAN_TAKE = "((COALESCE(f.isBooked, 0) = 0 AND " + IN_FORCE + " = 0) OR (f.occupancy = 'Double' AND COALESCE(f.isBooked, 0) = 1 AND " + IN_FORCE + " = 1))";
    private static final String AVAILABLE = " AND " + CAN_TAKE;

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            requireAdmin(p);
            String path = request.getPathInfo() == null ? "" : request.getPathInfo();
            switch (path) {
                case "/placements": return placements(c, request);
                case "/hierarchy": return hierarchy(c, param(request, "level"), intParam(request, "parent", 0));
                case "/flats": return flatsOnFloor(c, intParam(request, "floor", 0));
                case "/candidates": return candidates(c, param(request, "q"));
                case "/summary": return summary(c);
                case "/template": UserAdminServlet.csv(response, "allotments-template.csv", UserAdminServlet.line(java.util.Arrays.asList("employee_code", "flat_name", "booking_date"))); return null;
                case "/export": UserAdminServlet.csv(response, "allotments-export.csv", exportAllotments(c, request)); return null;
                default: throw fail(404, "Unknown allotment endpoint.");
            }
        });
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            requireAdmin(p);
            switch (param(request, "action")) {
                case "book": return book(c, p, request);
                case "direct": return direct(c, p, request);
                case "vacate": return vacate(c, p, request);
                case "csv-preview": return importCsv(c, p, request, false);
                case "csv-confirm": return importCsv(c, p, request, true);
                default: throw fail(400, "Unsupported action.");
            }
        });
    }

    private static void requireAdmin(Principal p) {
        if (!p.isAdmin()) throw fail(403, "Super Admin access is required to allot or vacate quarters.");
        if (p.userId() < 1) throw fail(403, "Your user record could not be resolved.");
    }

    /**
     * Colony-wide counts for the Allotment Screen. Occupied = flats with an allotment in force (is_allocated = 0); Vacant = the rest;
     * Vacated = closed allotment records (is_allocated = 1), i.e. how many times a quarter was given up.
     */
    private Object summary(Connection c) throws SQLException {
        int total = count(c, "SELECT COUNT(*) FROM flat WHERE isDeleted = 0");
        int occupied = count(c, "SELECT COUNT(DISTINCT x.flat_fk_id) FROM accommodation_allotment x JOIN flat f ON f.flat_pk_id = x.flat_fk_id AND f.isDeleted = 0 "
                + "WHERE COALESCE(x.is_deleted, 0) = 0 AND COALESCE(x.is_allocated, 0) = 0");
        int vacated = count(c, "SELECT COUNT(*) FROM accommodation_allotment WHERE COALESCE(is_deleted, 0) = 0 AND is_allocated = 1");
        return map("total", total, "occupied", occupied, "vacant", Math.max(0, total - occupied), "vacated", vacated);
    }
    /** Vacant flats with their full placement, for the "Allot quarter" picker. */
    private Object placements(Connection c, HttpServletRequest request) throws SQLException {
        StringBuilder where = new StringBuilder(AVAILABLE);
        List<Object> params = new ArrayList<>();
        int sub = intParam(request, "subAccommodation", 0);
        if (sub > 0) { where.append(" AND sa.sub_accommodation_pk_id = ?"); params.add(sub); }
        String q = param(request, "q");
        if (!q.isEmpty()) {
            where.append(" AND (f.flat_name LIKE ? OR t.tower_name LIKE ? OR fl.floor_name LIKE ? OR sa.sub_accommodation_name LIKE ?)");
            for (int i = 0; i < 4; i++) params.add(like(q));
        }
        int total = count(c, "SELECT COUNT(*)" + PLACEMENT_FROM + where, params);
        int page = page(request), size = pageSize(request);
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add((page - 1) * size);
        List<Map<String, Object>> rows = rows(c, "SELECT f.flat_pk_id AS flatId, f.flat_name AS flat, f.rent, f.buildup_area AS builtUpArea, "
                + "fl.floor_pk_id AS floorId, fl.floor_name AS floor, t.tower_pk_id AS towerId, t.tower_name AS tower, "
                + "sa.sub_accommodation_pk_id AS subAccommodationId, sa.sub_accommodation_name AS subAccommodation, "
                + "acc.accommodation_pk_id AS accommodationId, acc.accommodation_name AS accommodation"
                + PLACEMENT_FROM + where + " ORDER BY sa.sub_accommodation_name, t.tower_name, fl.floor_name, f.flat_name LIMIT ? OFFSET ?", pageParams);
        return paged(rows, total, page, size, "all");
    }

    // ------------------------------------------------------- allotment screen (original accommodation.jsp)

    /**
     * Cascading lists of the original Allotment screen: accommodation &rarr; acco_sub_acco_map &rarr; sub_accommodation
     * &rarr; sub_acco_tower_map &rarr; tower &rarr; tower_floor_map &rarr; floor (ids are varchar in the maps).
     */
    private Object hierarchy(Connection c, String level, int parent) throws SQLException {
        switch (level) {
            case "accommodations":
                return rows(c, "SELECT accommodation_pk_id AS id, accommodation_name AS name FROM accommodation WHERE COALESCE(is_deleted, 0) = 0 ORDER BY accommodation_name");
            case "subs":
                return rows(c, "SELECT DISTINCT s.sub_accommodation_pk_id AS id, s.sub_accommodation_name AS name FROM acco_sub_acco_map m "
                        + "JOIN sub_accommodation s ON s.sub_accommodation_pk_id = CAST(m.sub_accommodation_fk_id AS UNSIGNED) "
                        + "WHERE m.accommodation_fk_id = CAST(? AS CHAR) AND COALESCE(s.is_deleted, 0) = 0 ORDER BY s.sub_accommodation_name", parent);
            case "towers":
                return rows(c, "SELECT DISTINCT t.tower_pk_id AS id, t.tower_name AS name FROM sub_acco_tower_map m "
                        + "JOIN tower t ON t.tower_pk_id = CAST(m.tower_fk_id AS UNSIGNED) "
                        + "WHERE m.sub_accommodation_fk_id = CAST(? AS CHAR) AND COALESCE(t.isDeleted, 0) = 0 ORDER BY t.tower_name", parent);
            case "floors":
                return rows(c, "SELECT DISTINCT f.floor_pk_id AS id, f.floor_name AS name FROM tower_floor_map m "
                        + "JOIN floor f ON f.floor_pk_id = CAST(m.floor_fk_id AS UNSIGNED) "
                        + "WHERE m.tower_fk_id = CAST(? AS CHAR) AND COALESCE(f.isDeleted, 0) = 0 ORDER BY f.floor_name", parent);
            default:
                throw fail(400, "Unknown hierarchy level.");
        }
    }

    /**
     * "Flat List" for one floor. Occupied/Vacant follows the verified in-force rule (an accommodation_allotment row with
     * is_allocated = 0); flat.isBooked is returned beside it and any disagreement, or more than one in-force allotment, is
     * reported as a warning instead of being resolved by guessing. The original screen used flat.isBooked alone.
     */
    private Object flatsOnFloor(Connection c, int floor) throws SQLException {
        if (floor < 1) throw fail(400, "Select a floor.");
        List<Map<String, Object>> flats = rows(c, "SELECT f.flat_pk_id AS id, f.flat_name AS flat, f.buildup_area AS area, f.year_costruction AS year, "
                + "CASE WHEN f.flat_image_path IS NULL OR f.flat_image_path IN ('', 'null') THEN NULL ELSE CONCAT('api/registers/flat-photo?id=', f.flat_pk_id) END AS image, "
                + "COALESCE(f.isBooked, 0) AS isBooked, f.rent, f.occupancy, "
                + "(SELECT COUNT(*) FROM accommodation_allotment x WHERE x.flat_fk_id = f.flat_pk_id AND COALESCE(x.is_deleted, 0) = 0 AND COALESCE(x.is_allocated, 0) = 0) AS inForce, "
                + "cur.allotment_pk_id AS allotmentId, cur.emp_code AS employeeCode, " + com.jindal.portal.api.Scope.nameExpr("u") + " AS employeeName, cur.booking_date AS bookingDate "
                + "FROM flat f LEFT JOIN accommodation_allotment cur ON cur.allotment_pk_id = (SELECT MAX(x.allotment_pk_id) FROM accommodation_allotment x "
                + "WHERE x.flat_fk_id = f.flat_pk_id AND COALESCE(x.is_deleted, 0) = 0 AND COALESCE(x.is_allocated, 0) = 0)"
                + com.jindal.portal.api.Scope.userJoin("u", "cur.emp_code")
                + " WHERE f.isDeleted = 0 AND f.flat_pk_id IN (SELECT CAST(m.flat_fk_id AS UNSIGNED) FROM floor_flat_map m WHERE m.floor_fk_id = CAST(? AS CHAR)) "
                + "ORDER BY f.flat_pk_id", floor);
        int occupied = 0, warnings = 0;
        for (Map<String, Object> f : flats) {
            int inForce = ((Number) f.get("inForce")).intValue();
            boolean booked = ((Number) f.get("isBooked")).intValue() == 1;
            boolean occ = inForce > 0;
            f.put("status", occ ? "Occupied" : "Vacant");
            boolean dbl = "Double".equals(f.get("occupancy"));
            String warning = null;
            if (inForce > (dbl ? 2 : 1)) warning = inForce + " allotments are in force for this flat.";
            else if (occ && !booked) warning = "An allotment is in force but flat.isBooked = 0.";
            else if (!occ && booked) warning = "flat.isBooked = 1 but no allotment is in force.";
            f.put("warning", warning);
            // Book requires isBooked = 0 and no in-force allotment; Vacate requires exactly one in-force allotment.
            f.put("canAllot", (!occ && !booked) || (dbl && booked && inForce == 1));
            if (dbl && inForce == 1 && booked) f.put("status", "1 of 2 occupied");
            f.put("canVacate", inForce == 1 || (dbl && inForce == 2));
            if (occ) occupied++;
            if (warning != null) warnings++;
        }
        return map("floor", floor, "flats", flats, "total", flats.size(), "occupied", occupied, "vacant", flats.size() - occupied, "warnings", warnings);
    }

    /**
     * Requests that can receive a quarter: Final Approved (5) accommodation requests of employees without an in-force
     * allotment, and Final Approved shifting requests (Book rules of this servlet). The original "Requested Users" list
     * (AccommodationDAOImpl.getApprovedUser) also excluded shifting employees who still hold a quarter.
     */
    private Object candidates(Connection c, String q) throws SQLException {
        if (q.length() > 80) throw fail(400, "Search text is too long.");
        String like = like(q);
        String filter = q.isEmpty() ? "" : " AND (r.emp_code LIKE ? OR r.code LIKE ? OR " + com.jindal.portal.api.Scope.nameExpr("u") + " LIKE ?)";
        String base = "SELECT r.type, r.id, r.code AS requestCode, r.emp_code AS employeeCode, " + com.jindal.portal.api.Scope.nameExpr("u") + " AS employeeName, "
                + "r.req_date AS requestDate, r.requested AS requestedType FROM ("
                + "SELECT 'accommodation' AS type, a.accom_req_pk_id AS id, CONCAT('REQ', a.accom_req_pk_id) AS code, a.emp_code, a.req_date, a.types_of_quater AS requested "
                + "FROM accom_request a WHERE a.isDeleted = 0 AND a.status = 5 AND NOT EXISTS (SELECT 1 FROM accommodation_allotment x WHERE x.emp_code = a.emp_code "
                + "AND COALESCE(x.is_deleted, 0) = 0 AND COALESCE(x.is_allocated, 0) = 0) "
                + "UNION ALL SELECT 'shift', s.shift_req_pk_id, CONCAT('SFTREQ', s.shift_req_pk_id), s.emp_code, s.shift_req_date, COALESCE(NULLIF(s.quarter_type, ''), s.types_of_quater) "
                + "FROM shift_request s WHERE s.isDeleted = 0 AND s.status = 5) r" + com.jindal.portal.api.Scope.userJoin("u", "r.emp_code")
                + " WHERE 1 = 1" + filter + " ORDER BY r.type, r.id DESC LIMIT 50";
        return map("rows", q.isEmpty() ? rows(c, base) : rows(c, base, like, like, like));
    }

    // ------------------------------------------------------------------ book

    private Object book(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        return bookCore(c, p, param(request, "type"), intParam(request, "requestId", 0), intParam(request, "flatId", 0), intParam(request, "floorId", 0),
                intParam(request, "towerId", 0), intParam(request, "subAccommodationId", 0), param(request, "bookingDate"), param(request, "sharing"));
    }

    /** The sharing the Super Admin chose (Single / Double) must match the flat; empty = no check (CSV import). */
    private void checkSharing(Connection c, int flatId, String wanted) throws SQLException {
        if (wanted == null || wanted.isEmpty()) return;
        if (!"Single".equals(wanted) && !"Double".equals(wanted)) throw fail(400, "Sharing must be Single or Double.");
        Map<String, Object> f = one(c, "SELECT f.flat_name AS flat, COALESCE(f.occupancy, 'Single') AS occupancy FROM flat f WHERE f.flat_pk_id = ?", flatId);
        if (f != null && !wanted.equals(f.get("occupancy"))) throw fail(409, "Flat " + f.get("flat") + " is " + f.get("occupancy") + " sharing, but " + wanted + " was chosen.");
    }

    /** The one place a quarter is booked (the Allotment screen and the CSV import): same checks, one transaction per call. */
    private Object bookCore(Connection c, Principal p, String type, int requestId, int flatId, int floorId, int towerId, int subId, String rawDate, String sharing) throws SQLException {
        boolean shift = "shift".equals(type);
        if (!shift && !"accommodation".equals(type)) throw fail(400, "Request type must be accommodation or shift.");
        if (requestId < 1 || flatId < 1 || floorId < 1 || towerId < 1 || subId < 1) throw fail(400, "Select the request and a quarter (sub accommodation, tower, floor and flat).");
        String bookingDate = date(rawDate.isEmpty() ? today() : rawDate, "Booking date");

        String table = shift ? "shift_request" : "accom_request";
        String pk = shift ? "shift_req_pk_id" : "accom_req_pk_id";
        String code = (shift ? "SFTREQ" : "REQ") + requestId;
        Map<String, Object> req = one(c, "SELECT emp_code AS employeeCode, status, CAST(flat_fk_id AS CHAR) AS flatFk FROM " + table + " WHERE " + pk + " = ? AND isDeleted = 0", requestId);
        if (req == null) throw fail(404, "Request " + code + " was not found.");
        if (((Number) req.get("status")).intValue() != FINAL_APPROVED) throw fail(409, "Only Final Approved requests can be allotted a quarter.");
        String employeeCode = (String) req.get("employeeCode");
        if (employeeCode == null || employeeCode.isEmpty()) throw fail(409, "Request " + code + " has no employee code.");
        if (!shift) {
            Map<String, Object> current = one(c, "SELECT a.allotment_pk_id AS id, f.flat_name AS flat FROM accommodation_allotment a LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id "
                    + "WHERE a.emp_code = ? AND COALESCE(a.is_deleted, 0) = 0 AND COALESCE(a.is_allocated, 0) = 0 ORDER BY a.allotment_pk_id DESC LIMIT 1", employeeCode);
            if (current != null) {
                throw fail(409, "Employee " + employeeCode + " already holds quarter " + current.get("flat") + ". Vacate it first, or allot through a shifting request.");
            }
        }
        Map<String, Object> placement = one(c, "SELECT acc.accommodation_pk_id AS accommodationId, f.flat_name AS flat, t.tower_name AS tower, fl.floor_name AS floor, "
                + "sa.sub_accommodation_name AS subAccommodation" + PLACEMENT_FROM
                + " AND f.flat_pk_id = ? AND fl.floor_pk_id = ? AND t.tower_pk_id = ? AND sa.sub_accommodation_pk_id = ? ORDER BY acc.accommodation_pk_id LIMIT 1",
                flatId, floorId, towerId, subId);
        if (placement == null) throw fail(400, "The selected flat does not belong to the selected floor, tower and sub accommodation.");
        int accommodationId = ((Number) placement.get("accommodationId")).intValue();

        c.setAutoCommit(false);
        boolean requestChanged = false;
        try {
            Map<String, Object> flat = one(c, "SELECT flat_pk_id, COALESCE(isBooked, 0) AS booked FROM flat WHERE flat_pk_id = ? AND isDeleted = 0 FOR UPDATE", flatId);
            if (flat == null) throw fail(404, "The selected flat was not found.");
            checkSharing(c, flatId, sharing);
            if (count(c, "SELECT COUNT(*) FROM flat f WHERE f.flat_pk_id = ? AND " + CAN_TAKE, flatId) < 1) {
                throw fail(409, "Flat " + placement.get("flat") + " is not available any more (full or closed).");
            }
            int allotmentId = insert(c, "INSERT INTO accommodation_allotment (booked_by, booking_date, flat_fk_id, user_fk_id, accommodation_fk_id, floo_fk_id, is_deleted, "
                    + "sub_accommodation_fk_id, tower_fk_id, emp_code, is_allocated, vacant_date) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    p.userId(), bookingDate, flatId, null, accommodationId, floorId, 0, subId, towerId, employeeCode, 0, null);
            if (update(c, "UPDATE flat SET isBooked = 1 WHERE flat_pk_id = ?", flatId) != 1 && count(c, "SELECT COUNT(*) FROM flat WHERE flat_pk_id = ? AND isBooked = 1", flatId) < 1) {
                throw fail(409, "Flat " + placement.get("flat") + " is not available any more (full or closed).");
            }
            // Guarded request transition, last step before commit (accom_request is MyISAM and commits immediately).
            if (update(c, "UPDATE " + table + " SET status = ?, flat_fk_id = ? WHERE " + pk + " = ? AND isDeleted = 0 AND status = ?",
                    ALLOTED, shift ? (Object) flatId : (Object) String.valueOf(flatId), requestId, FINAL_APPROVED) != 1) {
                throw fail(409, "Request " + code + " is no longer awaiting allotment.");
            }
            requestChanged = true;
            c.commit();
            requestChanged = false;
            com.jindal.portal.api.Notifier.notify(c, employeeCode, false, code, code + ": quarter alloted",
                    "A quarter has been alloted against your request " + code + ": " + placement.get("flat") + ", " + placement.get("tower") + ", " + placement.get("floor") + ".");
            return map("success", true, "allotmentId", allotmentId, "requestCode", code, "status", "Alloted",
                    "flat", placement.get("flat"), "tower", placement.get("tower"), "floor", placement.get("floor"), "subAccommodation", placement.get("subAccommodation"));
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            if (requestChanged) {
                c.setAutoCommit(true);
                update(c, "UPDATE " + table + " SET status = ?, flat_fk_id = ? WHERE " + pk + " = ? AND status = ?",
                        FINAL_APPROVED, req.get("flatFk"), requestId, ALLOTED);
            }
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    /** Super Admin gives a flat straight to an employee, no request involved; the booking date may be any day up to today. */
    private Object direct(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        String emp = param(request, "employeeCode").trim();
        int flatId = intParam(request, "flatId", 0), floorId = intParam(request, "floorId", 0), towerId = intParam(request, "towerId", 0), subId = intParam(request, "subAccommodationId", 0);
        if (emp.isEmpty() || flatId < 1 || floorId < 1 || towerId < 1 || subId < 1) throw fail(400, "Enter the employee code and select a quarter (sub accommodation, tower, floor and flat).");
        String rawDate = param(request, "bookingDate"), sharing = param(request, "sharing");
        String bookingDate = date(rawDate.isEmpty() ? today() : rawDate, "Booking date");
        if (java.time.LocalDate.parse(bookingDate, java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy")).isAfter(java.time.LocalDate.now())) throw fail(400, "Booking date cannot be in the future.");
        if (count(c, "SELECT COUNT(*) FROM user WHERE emp_code = ? AND COALESCE(is_deleted, 0) = 0", emp) < 1) throw fail(404, "No employee with code " + emp + " exists in the portal.");
        Map<String, Object> current = one(c, "SELECT f.flat_name AS flat FROM accommodation_allotment a LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id "
                + "WHERE a.emp_code = ? AND COALESCE(a.is_deleted, 0) = 0 AND COALESCE(a.is_allocated, 0) = 0 ORDER BY a.allotment_pk_id DESC LIMIT 1", emp);
        if (current != null) throw fail(409, "Employee " + emp + " already holds quarter " + current.get("flat") + ". Vacate it first.");
        Map<String, Object> placement = one(c, "SELECT acc.accommodation_pk_id AS accommodationId, f.flat_name AS flat, t.tower_name AS tower, fl.floor_name AS floor, "
                + "sa.sub_accommodation_name AS subAccommodation" + PLACEMENT_FROM
                + " AND f.flat_pk_id = ? AND fl.floor_pk_id = ? AND t.tower_pk_id = ? AND sa.sub_accommodation_pk_id = ? ORDER BY acc.accommodation_pk_id LIMIT 1",
                flatId, floorId, towerId, subId);
        if (placement == null) throw fail(400, "The selected flat does not belong to the selected floor, tower and sub accommodation.");
        c.setAutoCommit(false);
        try {
            Map<String, Object> flat = one(c, "SELECT COALESCE(isBooked, 0) AS booked FROM flat WHERE flat_pk_id = ? AND isDeleted = 0 FOR UPDATE", flatId);
            if (flat == null) throw fail(404, "The selected flat was not found.");
            checkSharing(c, flatId, sharing);
            if (count(c, "SELECT COUNT(*) FROM flat f WHERE f.flat_pk_id = ? AND " + CAN_TAKE, flatId) < 1) {
                throw fail(409, "Flat " + placement.get("flat") + " is not available any more (full or closed).");
            }
            int allotmentId = insert(c, "INSERT INTO accommodation_allotment (booked_by, booking_date, flat_fk_id, user_fk_id, accommodation_fk_id, floo_fk_id, is_deleted, "
                    + "sub_accommodation_fk_id, tower_fk_id, emp_code, is_allocated, vacant_date) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    p.userId(), bookingDate, flatId, null, ((Number) placement.get("accommodationId")).intValue(), floorId, 0, subId, towerId, emp, 0, null);
            update(c, "UPDATE flat SET isBooked = 1 WHERE flat_pk_id = ?", flatId);
            c.commit();
            return map("success", true, "allotmentId", allotmentId, "flat", placement.get("flat"), "tower", placement.get("tower"), "floor", placement.get("floor"),
                    "subAccommodation", placement.get("subAccommodation"));
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    // ------------------------------------------------------------------ vacate

    private Object vacate(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        int allotmentId = intParam(request, "allotmentId", 0);
        int next = intParam(request, "status", 0);
        if (allotmentId < 1) throw fail(400, "A valid allotment is required.");
        if (next != VACANT && next != PERMANENT_VACANT) throw fail(400, "Choose Temporary (10) or Permanent (11) vacate.");
        String vacantDate = date(param(request, "vacantDate").isEmpty() ? today() : param(request, "vacantDate"), "Vacate date");

        c.setAutoCommit(false);
        String requestTable = null, requestPk = null;
        int requestId = 0;
        boolean requestChanged = false;
        try {
            Map<String, Object> allotment = one(c, "SELECT allotment_pk_id, emp_code AS employeeCode, flat_fk_id AS flatId, COALESCE(is_allocated, 0) AS released "
                    + "FROM accommodation_allotment WHERE allotment_pk_id = ? AND COALESCE(is_deleted, 0) = 0 FOR UPDATE", allotmentId);
            if (allotment == null) throw fail(404, "Allotment was not found.");
            if (((Number) allotment.get("released")).intValue() != 0) throw fail(409, "This allotment has already been vacated.");
            Object flatValue = allotment.get("flatId");
            String employeeCode = (String) allotment.get("employeeCode");
            if (flatValue == null || employeeCode == null) throw fail(409, "This allotment has no flat or employee recorded; it cannot be vacated automatically.");
            int flatId = ((Number) flatValue).intValue();

            // The request that produced this allotment: same employee, status 8 Alloted, same flat.
            List<Map<String, Object>> linked = rows(c, "SELECT 'accom_request' AS tbl, 'accom_req_pk_id' AS pkName, accom_req_pk_id AS id FROM accom_request "
                    + "WHERE isDeleted = 0 AND emp_code = ? AND status = ? AND flat_fk_id = ? "
                    + "UNION ALL SELECT 'shift_request', 'shift_req_pk_id', shift_req_pk_id FROM shift_request WHERE isDeleted = 0 AND emp_code = ? AND status = ? AND flat_fk_id = ?",
                    employeeCode, ALLOTED, String.valueOf(flatId), employeeCode, ALLOTED, flatId);
            // No linked request is fine: direct and imported allotments have none, so only the allotment and the flat are closed.
            if (linked.size() > 1) throw fail(409, "More than one Alloted request is linked to this allotment; the data is ambiguous. Nothing was changed.");
            if (linked.size() == 1) {
                requestTable = "accom_request".equals(linked.get(0).get("tbl")) ? "accom_request" : "shift_request";
                requestPk = "accom_request".equals(requestTable) ? "accom_req_pk_id" : "shift_req_pk_id";
                requestId = ((Number) linked.get(0).get("id")).intValue();
            }

            one(c, "SELECT flat_pk_id FROM flat WHERE flat_pk_id = ? FOR UPDATE", flatId);
            if (update(c, "UPDATE accommodation_allotment SET is_allocated = 1, vacant_date = ? WHERE allotment_pk_id = ? AND COALESCE(is_allocated, 0) = 0", vacantDate, allotmentId) != 1) {
                throw fail(409, "This allotment has already been vacated.");
            }
            // 33 flats carry more than one in-force allotment in the existing data: keep such a flat booked
            // while another allotment on it remains in force.
            boolean stillOccupied = count(c, "SELECT COUNT(*) FROM accommodation_allotment WHERE flat_fk_id = ? AND allotment_pk_id <> ? "
                    + "AND COALESCE(is_deleted, 0) = 0 AND COALESCE(is_allocated, 0) = 0", flatId, allotmentId) > 0;
            // Released flat: drop the occupant's name from the note ("Single - Md Razique Ali" -> "Single"); notes without " - " stay as they are.
            if (!stillOccupied) update(c, "UPDATE flat SET isBooked = 0, description = CASE WHEN description LIKE '% - %' THEN TRIM(SUBSTRING_INDEX(description, ' - ', 1)) ELSE description END WHERE flat_pk_id = ?", flatId);
            if (requestTable != null) {
                if (update(c, "UPDATE " + requestTable + " SET status = ? WHERE " + requestPk + " = ? AND isDeleted = 0 AND status = ?", next, requestId, ALLOTED) != 1) {
                    throw fail(409, "The linked request is no longer in Alloted status. Nothing was changed.");
                }
                requestChanged = true;
            }
            c.commit();
            requestChanged = false;
            return map("success", true, "allotmentId", allotmentId, "vacantDate", vacantDate, "flatReleased", !stillOccupied,
                    "requestCode", requestTable == null ? "" : ("accom_request".equals(requestTable) ? "REQ" : "SFTREQ") + requestId,
                    "status", next == VACANT ? "Vacant" : "Permanent Vacant");
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            if (requestChanged) {
                c.setAutoCommit(true);
                update(c, "UPDATE " + requestTable + " SET status = ? WHERE " + requestPk + " = ? AND status = ?", ALLOTED, requestId, next);
            }
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    /** Validates a legacy dd/MM/yyyy date (strict) and returns it normalised. */
    private static String date(String value, String label) {
        SimpleDateFormat format = new SimpleDateFormat("dd/MM/yyyy");
        format.setLenient(false);
        try {
            if (!value.matches("\\d{2}/\\d{2}/\\d{4}")) throw new ParseException(value, 0);
            return format.format(format.parse(value));
        } catch (ParseException e) {
            throw fail(400, label + " must be a valid date in dd/MM/yyyy format.");
        }
    }

    // ------------------------------------------------------------------ CSV: template / export / upload (preview, then confirm)

    private String exportAllotments(Connection c, HttpServletRequest request) throws SQLException {
        String view = param(request, "view"), q = param(request, "q");
        StringBuilder sql = new StringBuilder("SELECT a.emp_code AS code, (SELECT " + com.jindal.portal.api.Scope.nameExpr("u") + " FROM user u WHERE u.emp_code = a.emp_code AND u.is_deleted = 0 ORDER BY u.user_pk_id DESC LIMIT 1) AS name, "
                + "f.flat_name AS flat, t.tower_name AS tower, fl.floor_name AS floor, sa.sub_accommodation_name AS sub, a.booking_date AS bookingDate, a.vacant_date AS vacantDate, COALESCE(a.is_allocated, 0) AS released "
                + "FROM accommodation_allotment a LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id LEFT JOIN floor fl ON fl.floor_pk_id = a.floo_fk_id LEFT JOIN tower t ON t.tower_pk_id = a.tower_fk_id "
                + "LEFT JOIN sub_accommodation sa ON sa.sub_accommodation_pk_id = a.sub_accommodation_fk_id WHERE COALESCE(a.is_deleted, 0) = 0");
        List<Object> params = new ArrayList<>();
        if ("current".equals(view)) sql.append(" AND COALESCE(a.is_allocated, 0) = 0");
        else if ("vacated".equals(view)) sql.append(" AND COALESCE(a.is_allocated, 0) = 1");
        if (!q.isEmpty()) { sql.append(" AND (a.emp_code LIKE ? OR f.flat_name LIKE ? OR t.tower_name LIKE ?)"); for (int i = 0; i < 3; i++) params.add(like(q)); }
        sql.append(" ORDER BY a.allotment_pk_id DESC LIMIT 50000");
        StringBuilder out = new StringBuilder(UserAdminServlet.line(java.util.Arrays.asList("employee_code", "employee_name", "flat_name", "tower", "floor", "sub_accommodation", "booking_date", "vacant_date", "status")));
        for (Map<String, Object> r : rows(c, sql.toString(), params)) {
            out.append(UserAdminServlet.line(java.util.Arrays.asList(r.get("code"), r.get("name"), r.get("flat"), r.get("tower"), r.get("floor"), r.get("sub"), r.get("bookingDate"), r.get("vacantDate"),
                    ((Number) r.get("released")).intValue() == 0 ? "Current" : "Vacated")));
        }
        return out.toString();
    }

    /** One CSV row -> the ids bookCore needs, or a failure naming the problem. Reads only. */
    private Map<String, Object> resolveRow(Connection c, String employeeCode, String flatName, String rawDate) throws SQLException {
        if (!employeeCode.matches("[A-Za-z0-9._\\-]{2,30}")) throw fail(400, "Employee code is missing or invalid.");
        if (flatName.isEmpty() || flatName.length() > 100) throw fail(400, "Flat name is missing.");
        String bookingDate = date(rawDate.isEmpty() ? today() : rawDate, "Booking date");
        String type = "accommodation";
        Map<String, Object> req = one(c, "SELECT accom_req_pk_id AS id FROM accom_request WHERE emp_code = ? AND isDeleted = 0 AND status = ? ORDER BY accom_req_pk_id DESC LIMIT 1", employeeCode, FINAL_APPROVED);
        if (req == null) {
            type = "shift";
            req = one(c, "SELECT shift_req_pk_id AS id FROM shift_request WHERE emp_code = ? AND isDeleted = 0 AND status = ? ORDER BY shift_req_pk_id DESC LIMIT 1", employeeCode, FINAL_APPROVED);
        }
        if (req == null) throw fail(409, "Employee " + employeeCode + " has no Final Approved request waiting for a quarter.");
        if ("accommodation".equals(type)) {
            Map<String, Object> current = one(c, "SELECT f.flat_name AS flat FROM accommodation_allotment a LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id WHERE a.emp_code = ? AND COALESCE(a.is_deleted, 0) = 0 AND COALESCE(a.is_allocated, 0) = 0 LIMIT 1", employeeCode);
            if (current != null) throw fail(409, "Employee " + employeeCode + " already holds quarter " + current.get("flat") + ". Vacate it first.");
        }
        String cols = "SELECT f.flat_pk_id AS flatId, fl.floor_pk_id AS floorId, t.tower_pk_id AS towerId, sa.sub_accommodation_pk_id AS subId" + PLACEMENT_FROM + " AND LOWER(TRIM(f.flat_name)) = LOWER(?)";
        List<Map<String, Object>> any = rows(c, cols + " ORDER BY f.flat_pk_id LIMIT 50", flatName);
        if (any.isEmpty()) throw fail(404, "Flat \"" + flatName + "\" was not found.");
        if (any.stream().map(r -> String.valueOf(r.get("flatId"))).distinct().count() > 1) throw fail(409, "More than one flat is called \"" + flatName + "\". Use the Allotment screen for this one.");
        List<Map<String, Object>> free = rows(c, cols + AVAILABLE + " ORDER BY f.flat_pk_id LIMIT 1", flatName);
        if (free.isEmpty()) throw fail(409, "Flat \"" + flatName + "\" is not vacant.");
        Map<String, Object> f = free.get(0);
        return map("type", type, "requestId", ((Number) req.get("id")).intValue(), "flatId", ((Number) f.get("flatId")).intValue(), "floorId", ((Number) f.get("floorId")).intValue(),
                "towerId", ((Number) f.get("towerId")).intValue(), "subId", ((Number) f.get("subId")).intValue(), "date", bookingDate);
    }

    /** Upload: columns employee_code, flat_name, booking_date (dd/mm/yyyy, empty = today). Preview writes nothing; confirm books each valid row with bookCore. */
    private Object importCsv(Connection c, Principal p, HttpServletRequest request, boolean confirm) throws SQLException, IOException {
        List<List<String>> table = UserAdminServlet.readTable(request);
        List<String> head = new ArrayList<>();
        for (String h : table.get(0)) head.add(h == null ? "" : h.trim().toLowerCase(java.util.Locale.ROOT).replace("\uFEFF", ""));
        int ie = head.indexOf("employee_code"), iflat = head.indexOf("flat_name"), idate = head.indexOf("booking_date");
        if (ie < 0 || iflat < 0) throw fail(400, "The first row must have the columns employee_code and flat_name (booking_date is optional). Use the template.");
        if (table.size() - 1 > 500) throw fail(400, "At most 500 rows per upload.");
        java.util.Set<String> seenEmp = new java.util.HashSet<>(), seenFlat = new java.util.HashSet<>();
        List<Map<String, Object>> out = new ArrayList<>();
        int ok = 0, bad = 0;
        for (int i = 1; i < table.size(); i++) {
            List<String> row = table.get(i);
            String emp = ie < row.size() ? UserOps.raw(java.util.Collections.singletonMap("k", row.get(ie)), "k") : "";
            String flat = iflat < row.size() ? UserOps.raw(java.util.Collections.singletonMap("k", row.get(iflat)), "k") : "";
            String dt = idate >= 0 && idate < row.size() ? row.get(idate).trim() : "";
            if (emp.isEmpty() && flat.isEmpty() && dt.isEmpty()) continue;
            String action, message;
            try {
                if (!seenEmp.add(emp.toLowerCase())) throw fail(409, "Employee " + emp + " appears twice in this file.");
                if (!seenFlat.add(flat.toLowerCase())) throw fail(409, "Flat " + flat + " appears twice in this file.");
                Map<String, Object> r = resolveRow(c, emp, flat, dt);
                if (confirm) {
                    Map<String, Object> res = (Map<String, Object>) bookCore(c, p, (String) r.get("type"), (Integer) r.get("requestId"), (Integer) r.get("flatId"), (Integer) r.get("floorId"), (Integer) r.get("towerId"), (Integer) r.get("subId"), (String) r.get("date"), "");
                    action = "applied"; message = res.get("requestCode") + " alloted " + res.get("flat");
                } else { action = "ok"; message = "Will allot " + flat + " (" + ("shift".equals(r.get("type")) ? "shifting" : "accommodation") + " request) from " + r.get("date") + "."; }
                ok++;
            } catch (RuntimeException | SQLException e) {
                action = confirm ? "failed" : "error"; message = e.getMessage(); bad++;
            }
            out.add(map("line", i + 1, "employeeCode", emp, "flat", flat, "action", action, "message", message));
        }
        if (out.isEmpty()) throw fail(400, "The file has no data rows.");
        return map("confirmed", confirm, "total", out.size(), "ok", ok, "failed", bad, "rows", out);
    }
}