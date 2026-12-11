package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import com.jindal.portal.api.Scope;
import com.jindal.portal.security.Principal;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.servlet.ServletException;
import javax.servlet.annotation.MultipartConfig;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.Part;

/**
 * Read-only registers: accommodation inventory ({@code flat} with its floor/tower/sub-accommodation
 * hierarchy), allotments ({@code accommodation_allotment}) and assets ({@code asset},
 * {@code asset_category_map}, {@code flat_asset_map}).
 */
@WebServlet(name = "RegisterServlet", urlPatterns = "/api/registers/*")
@MultipartConfig(maxFileSize = 2 * 1024 * 1024, maxRequestSize = 3 * 1024 * 1024, fileSizeThreshold = 256 * 1024)
public class RegisterServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;

    /**
     * Current allotment. In the original application {@code is_allocated = 0} marks an allotment that is in
     * force and {@code vacantFlat} sets it to 1 together with {@code vacant_date} (verified against the
     * live data: 984 current rows with no vacate date, request status 8 &harr; is_allocated 0).
     */
    static final String CURRENT = "COALESCE(is_allocated, 0) = 0";

    /** Hierarchy maps hold ids as varchar and have no indexes; grouped derived tables keep this to one pass each. */
    private static final String FLAT_FROM = " FROM flat f"
            + " LEFT JOIN (SELECT flat_fk_id, MIN(CAST(floor_fk_id AS UNSIGNED)) AS floor_id FROM floor_flat_map GROUP BY flat_fk_id) ffm ON ffm.flat_fk_id = CAST(f.flat_pk_id AS CHAR)"
            + " LEFT JOIN floor fl ON fl.floor_pk_id = ffm.floor_id"
            + " LEFT JOIN (SELECT floor_fk_id, MIN(CAST(tower_fk_id AS UNSIGNED)) AS tower_id FROM tower_floor_map GROUP BY floor_fk_id) tfm ON tfm.floor_fk_id = CAST(fl.floor_pk_id AS CHAR)"
            + " LEFT JOIN tower t ON t.tower_pk_id = tfm.tower_id"
            + " LEFT JOIN (SELECT tower_fk_id, MIN(CAST(sub_accommodation_fk_id AS UNSIGNED)) AS sub_id FROM sub_acco_tower_map GROUP BY tower_fk_id) stm ON stm.tower_fk_id = CAST(t.tower_pk_id AS CHAR)"
            + " LEFT JOIN sub_accommodation sa ON sa.sub_accommodation_pk_id = stm.sub_id"
            + " LEFT JOIN (SELECT flat_fk_id, MAX(allotment_pk_id) AS allotment_id FROM accommodation_allotment WHERE COALESCE(is_deleted, 0) = 0 AND " + CURRENT + " GROUP BY flat_fk_id) cur ON cur.flat_fk_id = f.flat_pk_id"
            + " LEFT JOIN accommodation_allotment al ON al.allotment_pk_id = cur.allotment_id"
            + Scope.userJoin("u", "al.emp_code") + " WHERE f.isDeleted = 0";

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if ("/flat-photo".equals(request.getPathInfo())) { flatPhoto(request, response); return; }
        respond(request, response, (c, p) -> {
            String path = request.getPathInfo() == null ? "" : request.getPathInfo();
            switch (path) {
                case "/flats": return flats(c, p, request);
                case "/flats-export": UserAdminServlet.csv(response, "flats-" + ("1".equals(param(request, "free")) ? "vacant" : "all") + ".csv", flatsExport(c, p, request)); return null;
                case "/flat": return flat(c, p, intParam(request, "id", 0));
                case "/allotments": return allotments(c, p, request);
                case "/assets": return assets(c, p, request);
                case "/lookups": return lookups(c);
                default: throw fail(404, "Unknown register.");
            }
        });
    }

    /** Super Admin corrections of quarter (flat) and asset master data. No row is created or removed here. */
    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
            String path = request.getPathInfo() == null ? "" : request.getPathInfo();
            if ("/asset".equals(path) && "add".equals(param(request, "action"))) return addAsset(c, request);
            int id = intParam(request, "id", 0);
            if (id < 1) throw fail(400, "A valid ID is required.");
            switch (path) {
                case "/flat": return editFlat(c, request, id);
                case "/asset": {
                    String name = text(request, "name", "Asset name", 255, true);
                    String description = text(request, "description", "Description", 255, false);
                    String unit = text(request, "unitType", "Unit type", 255, false);
                    if (update(c, "UPDATE asset SET asset_name = ?, description = ?, asset_UnitType = ? WHERE asset_Pk_Id = ? AND COALESCE(is_deleted, 0) = 0", name, description, unit, id) != 1) {
                        throw fail(404, "Asset was not found.");
                    }
                    return map("success", true, "id", id);
                }
                default: throw fail(404, "Unknown register.");
            }
        });
    }

    /** Super Admin: a new asset (code must be unique among live assets) with its category, in one transaction. */
    private Object addAsset(Connection c, HttpServletRequest request) throws SQLException {
        String code = text(request, "code", "Asset code", 255, true);
        if (!code.matches("[A-Za-z0-9._\\- /]{1,60}")) throw fail(400, "Asset code may contain letters, digits, space, dot, dash, slash and underscore (up to 60).");
        String name = text(request, "name", "Asset name", 255, true);
        String description = text(request, "description", "Description", 255, false);
        String unit = text(request, "unitType", "Unit type", 255, false);
        int category = intParam(request, "categoryId", 0);
        if (category < 1 || count(c, "SELECT COUNT(*) FROM asset_category WHERE asset_category_pk_id = ? AND COALESCE(is_deleted, 0) = 0", category) != 1) throw fail(400, "Select an asset category.");
        if (count(c, "SELECT COUNT(*) FROM asset WHERE LOWER(TRIM(asset_code)) = LOWER(?) AND COALESCE(is_deleted, 0) = 0", code) > 0) throw fail(409, "Asset code " + code + " already exists.");
        c.setAutoCommit(false);
        try {
            int id = insert(c, "INSERT INTO asset (asset_code, asset_name, description, asset_UnitType, is_deleted) VALUES (?,?,?,?,0)", code, name, description, unit);
            if (id < 1) throw new SQLException("Asset insert returned no key");
            update(c, "INSERT INTO asset_category_map (asset_category_fk_id, asset_fk_id) VALUES (?, ?)", String.valueOf(category), String.valueOf(id));
            c.commit();
            return map("success", true, "id", id, "code", code);
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }
    /** The only inputs the quarter edit accepts. Quarter name, tower, floor and the booked flag are read-only: managed through allotment. */
    private static final Set<String> FLAT_FIELDS = Set.of("id", "description", "rent", "builtUpArea", "yearOfConstruction", "civilIncharge", "constructionDone", "lastPainted");

    /**
     * Quarter edit (Super Admin). Editable: description, rent, built-up area, year of construction, civil in-charge, construction done,
     * last painted date and the photo (JPG / PNG up to 2 MB, stored under documents.basePath as YYYYMM/..., only the path goes to the DB).
     * Any other field is answered with 400 naming it; nothing is ever ignored silently. Construction done, last painted date and the photo
     * change only when they are sent; the five older fields keep their behaviour (an empty value clears it).
     */
    private Object editFlat(Connection c, HttpServletRequest request, int id) throws SQLException, IOException {
        for (String name : Collections.list(request.getParameterNames())) {
            if (!FLAT_FIELDS.contains(name)) throw fail(400, "The field '" + name + "' cannot be edited here. Editable fields: description, rent, builtUpArea, yearOfConstruction, civilIncharge, constructionDone, lastPainted, photo.");
        }
        byte[] photo = null;
        String fileName = null;
        try {
            if (request.getContentType() != null && request.getContentType().toLowerCase().startsWith("multipart/")) {
                for (Part part : request.getParts()) {
                    if (part.getSubmittedFileName() == null || part.getSubmittedFileName().isEmpty() && part.getSize() == 0) continue;   // plain form fields and an empty file chooser
                    if (!"photo".equals(part.getName())) throw fail(400, "The file field '" + part.getName() + "' cannot be edited here. Only 'photo' accepts a file.");
                    if (part.getSize() > ProfileServlet.MAX_PHOTO) throw fail(400, "The photo must be 2 MB or smaller.");
                    try (InputStream in = part.getInputStream()) { photo = in.readNBytes(ProfileServlet.MAX_PHOTO + 1); }
                    if (photo.length > ProfileServlet.MAX_PHOTO) throw fail(400, "The photo must be 2 MB or smaller.");
                    fileName = part.getSubmittedFileName();
                }
            }
        } catch (IllegalStateException e) {
            throw fail(400, "The photo must be 2 MB or smaller.");
        } catch (ServletException e) {
            throw fail(400, "The quarter form could not be read.");
        }
        String description = text(request, "description", "Description", 255, false);
        String rent = text(request, "rent", "Rent", 12, false);
        if (rent != null && !rent.matches("\\d{1,9}(\\.\\d{1,2})?")) throw fail(400, "Rent must be a number such as 1500 or 1500.50.");
        String area = text(request, "builtUpArea", "Built-up area", 30, false);
        if (area != null && !area.matches("\\d{1,7}(\\.\\d{1,2})?")) throw fail(400, "Built-up area must be a number such as 850 or 850.5.");
        String year = text(request, "yearOfConstruction", "Year of construction", 4, false);
        if (year != null && !year.matches("(19|20)\\d{2}")) throw fail(400, "Year of construction must be a four-digit year.");
        String incharge = text(request, "civilIncharge", "Civil in-charge", 255, false);
        String occupancy = param(request, "occupancy");
        if (!occupancy.isEmpty() && !occupancy.equals("Single") && !occupancy.equals("Double")) throw fail(400, "Occupancy must be Single or Double.");

        List<String> sets = new ArrayList<>(List.of("description = ?", "rent = ?", "buildup_area = ?", "year_costruction = ?", "incharge_civil = ?", "occupancy = ?"));
        List<Object> params = new ArrayList<>(java.util.Arrays.asList(description, rent, area, year, incharge, occupancy.isEmpty() ? null : occupancy));
        if (request.getParameter("constructionDone") != null) {
            String done = text(request, "constructionDone", "Construction done", 100, false);
            if (done != null && !done.matches("[\\p{L}\\p{N} .,/()&'\\-]{1,100}")) throw fail(400, "Construction done contains characters that are not allowed.");
            sets.add("costruction_done = ?"); params.add(done);
        }
        if (request.getParameter("lastPainted") != null) {
            String painted = param(request, "lastPainted");
            String value = null;
            if (!painted.isEmpty()) {
                try {
                    LocalDate d = LocalDate.parse(painted);
                    if (d.isAfter(LocalDate.now())) throw fail(400, "Last painted date cannot be in the future.");
                    value = d + " 00:00:00";
                } catch (DateTimeParseException e) { throw fail(400, "Last painted date must be a valid date (yyyy-mm-dd)."); }
            }
            sets.add("last_painted_date = ?"); params.add(value);
        }
        Path target = null;
        if (photo != null) {
            String ext = ProfileServlet.imageExt(photo);
            if (ext == null) throw fail(400, "The photo must be a JPG or PNG image.");
            String base = databaseConfig.property("documents.basePath");
            if (base == null) throw fail(503, "Photo storage is not configured on this server (documents.basePath), so the photo cannot be saved. Nothing was changed.");
            Path root = Paths.get(base).toAbsolutePath().normalize();
            String relative = new java.text.SimpleDateFormat("yyyyMM").format(new java.util.Date()) + "/flat-" + id + "-" + System.currentTimeMillis() + "." + ext;
            target = root.resolve(relative).normalize();
            if (!target.startsWith(root)) throw fail(400, "Invalid photo path.");
            try { Files.createDirectories(target.getParent()); Files.write(target, photo); } catch (IOException e) { throw fail(503, "The photo could not be stored on the server."); }
            sets.add("flat_image_path = ?"); params.add(relative);
            sets.add("flat_file_name = ?"); params.add(fileName == null ? null : fileName.replaceAll("[^A-Za-z0-9._ -]", "_").substring(0, Math.min(255, fileName.length())));
        }
        params.add(id);
        int changed;
        try {
            changed = update(c, "UPDATE flat SET " + String.join(", ", sets) + " WHERE flat_pk_id = ? AND isDeleted = 0", params.toArray());
        } catch (SQLException e) {
            if (target != null) try { Files.deleteIfExists(target); } catch (IOException ignored) { /* nothing more to clean */ }
            throw e;
        }
        if (changed != 1) {
            if (target != null) try { Files.deleteIfExists(target); } catch (IOException ignored) { /* nothing more to clean */ }
            throw fail(404, "Quarter was not found.");
        }
        return map("success", true, "id", id, "photo", target != null);
    }

    /** GET /api/registers/flat-photo?id=: the quarter's stored photo (Super Admin). 404 when none is stored or the file is not on this server. */
    private void flatPhoto(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Path[] file = new Path[1];
        respond(request, response, (c, p) -> {
            if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
            Map<String, Object> row = one(c, "SELECT flat_image_path AS path FROM flat WHERE flat_pk_id = ? AND isDeleted = 0", intParam(request, "id", 0));
            Path target = row == null ? null : ProfileServlet.photoFile(databaseConfig, row.get("path"));
            if (target == null) throw fail(404, "No photo.");
            file[0] = target;
            return null;
        });
        if (file[0] == null || response.getStatus() != 200) return;
        response.resetBuffer();
        response.setContentType(file[0].getFileName().toString().toLowerCase().endsWith(".png") ? "image/png" : "image/jpeg");
        response.setHeader("Cache-Control", "private, max-age=300");
        response.setContentLengthLong(Files.size(file[0]));
        try (InputStream in = Files.newInputStream(file[0]); OutputStream out = response.getOutputStream()) { in.transferTo(out); }
    }
    private Object lookups(Connection c) throws SQLException {
        return map("subAccommodations", rows(c, "SELECT sub_accommodation_pk_id AS id, sub_accommodation_name AS name FROM sub_accommodation WHERE COALESCE(is_deleted, 0) = 0 ORDER BY sub_accommodation_name"),
                "assetCategories", rows(c, "SELECT asset_category_pk_id AS id, asset_category_name AS name FROM asset_category WHERE COALESCE(is_deleted, 0) = 0 ORDER BY asset_category_name"),
                "statuses", rows(c, "SELECT common_constant_id AS id, common_constant_name AS name, type FROM common_constant ORDER BY common_constant_id"));
    }

    /** CSV of every quarter (or only those with no allotment in force, free=1, the same rule as the Vacant card) for the Allotment screen's Total / Vacant lists. */
    private String flatsExport(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        if (!p.isAdmin()) throw fail(403, "Super Admin access is required for the accommodation register.");
        String where = "1".equals(param(request, "free")) ? " AND al.allotment_pk_id IS NULL" : "";
        StringBuilder out = new StringBuilder(UserAdminServlet.line(java.util.Arrays.asList("flat_name", "sub_accommodation", "tower", "floor", "status", "built_up_area", "year_of_construction", "rent", "employee_code", "employee_name", "booking_date")));
        for (Map<String, Object> r : rows(c, "SELECT f.flat_name AS flat, sa.sub_accommodation_name AS sub, t.tower_name AS tower, fl.floor_name AS floor, COALESCE(f.isBooked, 0) AS booked, f.buildup_area AS area, "
                + "f.year_costruction AS year, f.rent, al.emp_code AS code, " + Scope.nameExpr("u") + " AS name, al.booking_date AS bookingDate" + FLAT_FROM + where + " ORDER BY f.flat_name, f.flat_pk_id LIMIT 50000", new ArrayList<>())) {
            out.append(UserAdminServlet.line(java.util.Arrays.asList(r.get("flat"), r.get("sub"), r.get("tower"), r.get("floor"), ((Number) r.get("booked")).intValue() == 1 ? "Occupied" : "Vacant",
                    r.get("area"), r.get("year"), r.get("rent"), r.get("code"), r.get("name"), r.get("bookingDate"))));
        }
        return out.toString();
    }
    private Object flats(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        if (!p.isAdmin()) throw fail(403, "Super Admin access is required for the accommodation register.");
        StringBuilder where = new StringBuilder();
        List<Object> params = new ArrayList<>();
        String booked = param(request, "booked");
        if ("1".equals(booked)) where.append(" AND f.isBooked = 1");
        if ("0".equals(booked)) where.append(" AND COALESCE(f.isBooked, 0) = 0");
        if ("1".equals(param(request, "free"))) where.append(" AND al.allotment_pk_id IS NULL");
        int sub = intParam(request, "subAccommodation", 0);
        if (sub > 0) { where.append(" AND sa.sub_accommodation_pk_id = ?"); params.add(sub); }
        String q = param(request, "q");
        if (!q.isEmpty()) {
            where.append(" AND (f.flat_name LIKE ? OR f.description LIKE ? OR t.tower_name LIKE ? OR al.emp_code LIKE ? OR ").append(Scope.nameExpr("u")).append(" LIKE ?)");
            for (int i = 0; i < 5; i++) params.add(like(q));
        }
        int total = count(c, "SELECT COUNT(*)" + FLAT_FROM + where, params);
        String sort;
        switch (param(request, "sort")) {
            case "name": sort = "f.flat_name"; break;
            case "tower": sort = "t.tower_name"; break;
            case "rent": sort = "f.rent"; break;
            default: sort = "f.flat_pk_id";
        }
        String dir = "desc".equals(param(request, "dir")) ? " DESC" : " ASC";
        int page = page(request), size = pageSize(request);
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add((page - 1) * size);
        List<Map<String, Object>> rows = rows(c, "SELECT f.flat_pk_id AS id, f.flat_name AS flat, f.description, sa.sub_accommodation_name AS subAccommodation, "
                + "f.occupancy, (SELECT GROUP_CONCAT(DISTINCT CONCAT_WS(' - ', x.emp_code, COALESCE(NULLIF(TRIM(uu.name), ''), NULLIF(TRIM(CONCAT_WS(' ', uu.first_name, uu.last_name)), ''))) ORDER BY x.allotment_pk_id SEPARATOR '; ') FROM accommodation_allotment x LEFT JOIN user uu ON uu.emp_code = x.emp_code AND uu.is_deleted = 0 WHERE x.flat_fk_id = f.flat_pk_id AND COALESCE(x.is_deleted, 0) = 0 AND COALESCE(x.is_allocated, 0) = 0) AS occupants, "
                + "t.tower_name AS tower, fl.floor_name AS floor, f.rent, f.buildup_area AS builtUpArea, f.year_costruction AS yearOfConstruction, f.isBooked AS booked, al.emp_code AS occupantCode, "
                + Scope.nameExpr("u") + " AS occupantName, al.booking_date AS bookingDate" + FLAT_FROM + where
                + " ORDER BY " + sort + dir + ", f.flat_pk_id LIMIT ? OFFSET ?", pageParams);
        Map<String, Object> out = paged(rows, total, page, size, "all");
        out.put("summary", one(c, "SELECT COUNT(*) AS total, SUM(isBooked = 1) AS booked, SUM(COALESCE(isBooked, 0) = 0) AS vacant FROM flat WHERE isDeleted = 0"));
        return out;
    }

    private Object flat(Connection c, Principal p, int id) throws SQLException {
        if (!p.isAdmin()) throw fail(403, "Super Admin access is required for the accommodation register.");
        Map<String, Object> row = one(c, "SELECT f.flat_pk_id AS id, f.flat_name AS flat, f.description, sa.sub_accommodation_name AS subAccommodation, "
                + "f.occupancy, (SELECT GROUP_CONCAT(DISTINCT CONCAT_WS(' - ', x.emp_code, COALESCE(NULLIF(TRIM(uu.name), ''), NULLIF(TRIM(CONCAT_WS(' ', uu.first_name, uu.last_name)), ''))) ORDER BY x.allotment_pk_id SEPARATOR '; ') FROM accommodation_allotment x LEFT JOIN user uu ON uu.emp_code = x.emp_code AND uu.is_deleted = 0 WHERE x.flat_fk_id = f.flat_pk_id AND COALESCE(x.is_deleted, 0) = 0 AND COALESCE(x.is_allocated, 0) = 0) AS occupants, "
                + "t.tower_name AS tower, fl.floor_name AS floor, f.rent, f.buildup_area AS builtUpArea, f.isBooked AS booked, f.year_costruction AS yearOfConstruction, "
                + "f.incharge_civil AS civilIncharge, f.last_painted_date AS lastPainted, f.costruction_done AS constructionDone, (CASE WHEN f.flat_image_path IS NULL OR f.flat_image_path IN ('', 'null') THEN 0 ELSE 1 END) AS hasPhoto, al.emp_code AS occupantCode, " + Scope.nameExpr("u") + " AS occupantName, "
                + "u.email AS occupantEmail, al.booking_date AS bookingDate" + FLAT_FROM + " AND f.flat_pk_id = ?", id);
        if (row == null) throw fail(404, "Accommodation was not found.");
        row.put("assets", rows(c, "SELECT a.asset_name AS asset, a.asset_code AS code, ac.asset_category_name AS category, m.asset_quantity AS quantity "
                + "FROM flat_asset_map m JOIN asset a ON a.asset_Pk_Id = m.asset_fk_id LEFT JOIN asset_category ac ON ac.asset_category_pk_id = m.asset_cat_fk_id "
                + "WHERE m.flat_fk_id = CAST(? AS CHAR) ORDER BY ac.asset_category_name, a.asset_name", id));
        row.put("history", rows(c, "SELECT x.allotment_pk_id AS id, x.emp_code AS employeeCode, " + Scope.nameExpr("hu") + " AS employeeName, x.booking_date AS bookingDate, "
                + "x.vacant_date AS vacantDate, IF(COALESCE(x.is_allocated, 0) = 0, 1, 0) AS allocated FROM accommodation_allotment x" + Scope.userJoin("hu", "x.emp_code")
                + " WHERE x.flat_fk_id = ? AND COALESCE(x.is_deleted, 0) = 0 ORDER BY x.allotment_pk_id DESC LIMIT 20", id));
        row.put("openComplaints", count(c, "SELECT COUNT(*) FROM complaint WHERE isDeleted = 0 AND flat_fk_id = CAST(? AS CHAR) AND status IN (7, 9)", id));
        return row;
    }

    private Object allotments(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        List<String> views = new ArrayList<>();
        if (p.isAdmin()) views.add("all");
        if (p.isEmployee()) views.add("mine");
        if (views.isEmpty()) throw fail(403, "Your role has no access to allotment records.");
        String view = views.contains(param(request, "view")) ? param(request, "view") : views.get(0);
        StringBuilder where = new StringBuilder(" FROM accommodation_allotment a" + Scope.userJoin("u", "a.emp_code")
                + " LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id LEFT JOIN tower t ON t.tower_pk_id = a.tower_fk_id"
                + " LEFT JOIN floor fl ON fl.floor_pk_id = a.floo_fk_id LEFT JOIN sub_accommodation sa ON sa.sub_accommodation_pk_id = a.sub_accommodation_fk_id"
                + " WHERE COALESCE(a.is_deleted, 0) = 0");
        List<Object> params = new ArrayList<>();
        if ("mine".equals(view)) { where.append(" AND a.emp_code = ?"); params.add(p.employeeCode()); }
        String allocated = param(request, "allocated");
        // API keeps "allocated=1" meaning "currently allotted"; the column stores the inverse (0 = in force).
        if ("1".equals(allocated)) where.append(" AND COALESCE(a.is_allocated, 0) = 0");
        if ("0".equals(allocated)) where.append(" AND a.is_allocated = 1");
        String q = param(request, "q");
        if (!q.isEmpty()) {
            where.append(" AND (a.emp_code LIKE ? OR ").append(Scope.nameExpr("u")).append(" LIKE ? OR f.flat_name LIKE ? OR t.tower_name LIKE ?)");
            for (int i = 0; i < 4; i++) params.add(like(q));
        }
        int total = count(c, "SELECT COUNT(*)" + where, params);
        String sort = "date".equals(param(request, "sort")) ? dateExpr("a.booking_date") : "employee".equals(param(request, "sort")) ? "a.emp_code" : "a.allotment_pk_id";
        String dir = "asc".equals(param(request, "dir")) ? " ASC" : " DESC";
        int page = page(request), size = pageSize(request);
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add((page - 1) * size);
        List<Map<String, Object>> rows = rows(c, "SELECT a.allotment_pk_id AS id, a.emp_code AS employeeCode, " + Scope.nameExpr("u") + " AS employeeName, u.department, "
                + "f.flat_name AS flat, t.tower_name AS tower, fl.floor_name AS floor, sa.sub_accommodation_name AS subAccommodation, a.booking_date AS bookingDate, "
                + "a.vacant_date AS vacantDate, IF(COALESCE(a.is_allocated, 0) = 0, 1, 0) AS allocated, a.flat_fk_id AS flatId" + where + " ORDER BY " + sort + dir + ", a.allotment_pk_id DESC LIMIT ? OFFSET ?", pageParams);
        Map<String, Object> out = paged(rows, total, page, size, view);
        out.put("views", views);
        return out;
    }

    private Object assets(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        if (!p.isAdmin() && !p.isHelpdesk()) throw fail(403, "Your role has no access to the asset register.");
        StringBuilder where = new StringBuilder(" FROM asset a LEFT JOIN asset_category ac ON ac.asset_category_pk_id = "
                + "(SELECT MIN(CAST(m.asset_category_fk_id AS UNSIGNED)) FROM asset_category_map m WHERE m.asset_fk_id = CAST(a.asset_Pk_Id AS CHAR)) "
                + "WHERE COALESCE(a.is_deleted, 0) = 0");
        List<Object> params = new ArrayList<>();
        int category = intParam(request, "category", 0);
        if (category > 0) { where.append(" AND ac.asset_category_pk_id = ?"); params.add(category); }
        String q = param(request, "q");
        if (!q.isEmpty()) {
            where.append(" AND (a.asset_name LIKE ? OR a.asset_code LIKE ? OR a.description LIKE ? OR a.asset_UnitType LIKE ?)");
            for (int i = 0; i < 4; i++) params.add(like(q));
        }
        int total = count(c, "SELECT COUNT(*)" + where, params);
        String sort = "name".equals(param(request, "sort")) ? "a.asset_name" : "code".equals(param(request, "sort")) ? "a.asset_code" : "a.asset_Pk_Id";
        String dir = "asc".equals(param(request, "dir")) ? " ASC" : " DESC";
        int page = page(request), size = pageSize(request);
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add((page - 1) * size);
        List<Map<String, Object>> rows = rows(c, "SELECT a.asset_Pk_Id AS id, a.asset_code AS code, a.asset_name AS name, a.description, a.asset_UnitType AS unitType, "
                + "ac.asset_category_name AS category, (SELECT COUNT(DISTINCT fm.flat_fk_id) FROM flat_asset_map fm WHERE fm.asset_fk_id = CAST(a.asset_Pk_Id AS CHAR)) AS flats, "
                + "(SELECT SUM(fm.asset_quantity) FROM flat_asset_map fm WHERE fm.asset_fk_id = CAST(a.asset_Pk_Id AS CHAR)) AS installedQuantity"
                + where + " ORDER BY " + sort + dir + ", a.asset_Pk_Id DESC LIMIT ? OFFSET ?", pageParams);
        return paged(rows, total, page, size, "all");
    }
}
