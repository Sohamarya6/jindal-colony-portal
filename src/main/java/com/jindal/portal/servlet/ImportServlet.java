package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import com.jindal.portal.api.Allotments;
import com.jindal.portal.api.XlsxReader;
import com.jindal.portal.security.Principal;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.servlet.annotation.MultipartConfig;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.Part;

/**
 * Super Admin bulk load of accommodation allotments and assets from the Excel templates (or the same sheet saved as CSV).
 *
 * <ul>
 *   <li>{@code GET  /api/import/template?type=accommodation|assets} downloads the .xlsx template.</li>
 *   <li>{@code POST /api/import/{accommodation|assets}} with {@code file} and {@code confirm=0} (default) only validates (preview: nothing written);
 *       {@code confirm=1} validates again and writes every valid row in one transaction. A row that cannot be used is reported
 *       ("error" or "skipped") and left out; it never blocks the valid rows. Blank optional cells get defaults (see each import).</li>
 * </ul>
 * Nothing is ever deleted or overwritten except an existing asset's name, description and unit type (matched by asset code).
 * Allotted rows follow the same rules as Book (flat vacant, employee holds no other quarter, flat marked booked, {@code is_allocated = 0});
 * Vacated rows are history ({@code is_allocated = 1} with the vacant date) and leave the flat unchanged. No e-mail is sent.
 */
@WebServlet(name = "ImportServlet", urlPatterns = "/api/import/*")
@MultipartConfig(maxFileSize = 5 * 1024 * 1024, maxRequestSize = 6 * 1024 * 1024, fileSizeThreshold = 256 * 1024)
public class ImportServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;
    private static final int MAX_ROWS = 2000;
    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(java.time.format.ResolverStyle.STRICT);   // 31/02 is an error, not 28/02

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
            if (!"/template".equals(request.getPathInfo())) throw fail(404, "Unknown import.");
            String type = param(request, "type");
            if (CSV_TEMPLATES.containsKey(type)) { UserAdminServlet.csv(response, type + "-import-template.csv", CSV_TEMPLATES.get(type)); return null; }
            String file = "accommodation".equals(type) ? "Accommodation_Import_Template.xlsx" : "assets".equals(type) ? "Assets_Import_Template.xlsx"
                    : "structure".equals(type) ? "Structure_Import_Template.xlsx" : null;
            if (file == null) throw fail(400, "type must be accommodation, assets, structure, engineers or masters.");
            try (InputStream in = getServletContext().getResourceAsStream("/WEB-INF/templates/" + file)) {
                if (in == null) throw fail(404, "The template file is not installed.");
                response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
                response.setHeader("Content-Disposition", "attachment; filename=\"" + file + "\"");
                in.transferTo(response.getOutputStream());
            }
            return null;
        });
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
            String path = request.getPathInfo() == null ? "" : request.getPathInfo();
            boolean confirm = "1".equals(param(request, "confirm"));
            List<Map<String, String>> sheet = sheet(request);
            switch (path) {
                case "/accommodation": return accommodation(c, p, sheet, confirm);
                case "/assets": return assets(c, sheet, confirm);
                case "/structure": return structure(c, sheet, confirm);
                case "/engineers": return engineers(c, sheet, confirm);
                case "/masters": return masters(c, sheet, confirm);
                default: throw fail(404, "Unknown import.");
            }
        });
    }

    // ------------------------------------------------------------------ reading the upload

    /** Rows as header-name -> text (headers lower-cased, '_' = ' '); each row also carries "#line" (sheet row number). Blank, '#' note and header rows are dropped. */
    private static List<Map<String, String>> sheet(HttpServletRequest request) throws IOException {
        Part part;
        try { part = request.getPart("file"); } catch (IllegalStateException | javax.servlet.ServletException e) { throw fail(400, "The file is too large (5 MB at most)."); }
        if (part == null || part.getSize() == 0) throw fail(400, "Choose the filled template (.xlsx) or a .csv file.");
        String name = part.getSubmittedFileName() == null ? "" : part.getSubmittedFileName().toLowerCase(Locale.ROOT);
        List<List<String>> table;
        if (name.endsWith(".xlsx")) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (InputStream in = part.getInputStream()) { in.transferTo(buf); }
            table = XlsxReader.read(new java.io.ByteArrayInputStream(buf.toByteArray()));
        } else if (name.endsWith(".csv")) {
            table = UserAdminServlet.readTable(request);
        } else throw fail(400, "Upload the .xlsx template (or a .csv saved from it).");
        if (table.isEmpty()) throw fail(400, "The file is empty.");
        List<String> head = new ArrayList<>();
        for (String h : table.get(0)) head.add(h == null ? "" : h.replace("﻿", "").trim().toLowerCase(Locale.ROOT).replace('_', ' '));
        List<Map<String, String>> out = new ArrayList<>();
        for (int i = 1; i < table.size(); i++) {
            List<String> row = table.get(i);
            Map<String, String> m = new HashMap<>();
            boolean any = false;
            for (int k = 0; k < head.size() && k < row.size(); k++) {
                String v = row.get(k) == null ? "" : row.get(k).trim();
                if (!v.isEmpty()) any = true;
                m.put(head.get(k), v);
            }
            if (!any || (!row.isEmpty() && row.get(0).startsWith("#"))) continue;
            m.put("#line", String.valueOf(i + 1));
            m.put("#headers", String.join("|", head));
            out.add(m);
        }
        if (out.isEmpty()) throw fail(400, "The file has no data rows. Fill the sheet from row 2.");
        if (out.size() > MAX_ROWS) throw fail(400, "At most " + MAX_ROWS + " rows per upload.");
        return out;
    }

    private static String need(Map<String, String> r, String col) {
        String v = r.getOrDefault(col, "");
        if (v.isEmpty()) {
            if (!r.get("#headers").contains(col)) throw fail(400, "The column \"" + col + "\" is missing. Use the template.");
            throw fail(400, "\"" + col + "\" is empty.");
        }
        return v;
    }

    private static boolean example(Map<String, String> r) {
        return r.values().stream().anyMatch(v -> v.toUpperCase(Locale.ROOT).startsWith("EXAMPLE"));
    }

    private static final java.util.regex.Pattern LOOSE_DATE = java.util.regex.Pattern.compile("(\\d{1,2})[./-](\\d{1,2})[./-](\\d{2}|\\d{4})");

    /** dd/MM/yyyy, d.M.yyyy, dd-MM-yy, yyyy-MM-dd or an Excel serial number -> LocalDate. */
    private static LocalDate date(String v, String label) {
        try {
            if (v.matches("\\d{5}(\\.0+)?")) return LocalDate.of(1899, 12, 30).plusDays(Long.parseLong(v.replaceAll("\\..*", "")));
            if (v.matches("\\d{4}-\\d{2}-\\d{2}.*")) return LocalDate.parse(v.substring(0, 10));
            java.util.regex.Matcher m = LOOSE_DATE.matcher(v);
            if (m.matches()) {
                int y = Integer.parseInt(m.group(3));
                return LocalDate.of(y < 100 ? 2000 + y : y, Integer.parseInt(m.group(2)), Integer.parseInt(m.group(1)));
            }
            return LocalDate.parse(v, DMY);
        } catch (java.time.DateTimeException | ArithmeticException e) {
            throw fail(400, label + " must be a date like 03/11/2026.");
        }
    }

    /** "Single" or "Double" from the optional Occupancy (or Sharing) column; null when blank or not recognised. */
    private static String occupancyOf(Map<String, String> r) {
        String v = (r.getOrDefault("occupancy", "") + r.getOrDefault("sharing", "")).trim().toLowerCase(Locale.ROOT);
        return v.startsWith("double") ? "Double" : v.startsWith("single") ? "Single" : null;
    }

    /** Why one more person cannot be allotted to this flat, or null when there is room (Double sharing = 2 people, otherwise 1). */
    private static String fullReason(Connection c, int flatId, String fileOcc, int extra) throws SQLException {
        Map<String, Object> f = one(c, "SELECT COALESCE(f.isBooked, 0) AS booked, f.occupancy AS occ, (SELECT COUNT(*) FROM accommodation_allotment x WHERE x.flat_fk_id = f.flat_pk_id "
                + "AND COALESCE(x.is_deleted, 0) = 0 AND COALESCE(x.is_allocated, 0) = 0) AS n FROM flat f WHERE f.flat_pk_id = ? AND f.isDeleted = 0", flatId);
        if (f == null) return "The flat was not found.";
        int n = ((Number) f.get("n")).intValue() + extra;
        int cap = "Double".equals(fileOcc != null && !fileOcc.isEmpty() ? fileOcc : f.get("occ")) ? 2 : 1;
        if (n == 0 && ((Number) f.get("booked")).intValue() == 1) return "The flat is not vacant.";
        if (n >= cap) return "The flat is full (" + (cap == 2 ? "double sharing, 2 people" : "single, 1 person") + ").";
        return null;
    }

    /** Flat names are matched ignoring spaces, so "A1- 001" and "A1-001" are the same flat. */
    private static String flatKey(String name) { return name.replaceAll("\\s+", "").toLowerCase(Locale.ROOT); }

    /** Rows that are not valid are reported ("error"/"skipped") and left out; the valid rows are still imported. */
    private static Map<String, Object> report(boolean confirm, boolean applied, List<Map<String, Object>> rows, int failed) {
        long skipped = rows.stream().filter(x -> "skipped".equals(x.get("action"))).count();
        return map("confirmed", confirm, "applied", applied, "total", rows.size(), "ok", rows.size() - failed - skipped, "failed", failed, "skipped", skipped, "rows", rows);
    }

    private static Map<String, Object> line(Map<String, String> r, String key, String action, String message) {
        return map("line", Integer.parseInt(r.get("#line")), "key", key, "action", action, "message", message);
    }

    // ------------------------------------------------------------------ accommodation

    private Object accommodation(Connection c, Principal p, List<Map<String, String>> sheet, boolean confirm) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Map<String, Object>> plan = new ArrayList<>();
        Set<String> emps = new HashSet<>();
        Map<Integer, Integer> planned = new HashMap<>();
        int bad = 0;
        for (Map<String, String> r : sheet) {
            String key = r.getOrDefault("employee code", "") + " / " + r.getOrDefault("flat name", "");
            try {
                if (example(r)) throw fail(400, "This is the example row. Delete it.");
                // The flat is found by its name (and the tower when given); Accommodation Type / Sub Accommodation / Floor may be blank or free text.
                String flatName = need(r, "flat name"), tower = r.getOrDefault("tower", "");
                Map<String, Object> flat = one(c, "SELECT COUNT(DISTINCT f.flat_pk_id) AS n, MIN(f.flat_pk_id) AS flatId, MIN(fl.floor_pk_id) AS floorId, MIN(t.tower_pk_id) AS towerId, "
                        + "MIN(sa.sub_accommodation_pk_id) AS subId, MIN(acc.accommodation_pk_id) AS accId" + AllotmentServlet.PLACEMENT_FROM
                        + " AND REPLACE(LOWER(TRIM(f.flat_name)), ' ', '') = ?" + (tower.isEmpty() ? "" : " AND LOWER(TRIM(t.tower_name)) = ?"),
                        tower.isEmpty() ? new Object[] { flatKey(flatName) } : new Object[] { flatKey(flatName), tower.toLowerCase(Locale.ROOT) });
                int n = ((Number) flat.get("n")).intValue();
                if (n == 0) throw fail(404, "No flat called " + flatName + (tower.isEmpty() ? "" : " in tower " + tower) + ". Import the quarters first.");
                if (n > 1) throw fail(409, "More than one flat matches; the placement is not unique.");
                int flatId = ((Number) flat.get("flatId")).intValue();

                String emp = r.getOrDefault("employee code", ""), status = r.getOrDefault("status", ""), who = r.getOrDefault("employee name", "");
                if (!emp.matches("[A-Za-z0-9._\\-]{2,30}") || emp.matches("(?i).*vendor.*")) {
                    // Not an employee (empty, "Vendor Code-…", …): nothing to allot. A named occupant or a status such as Under Maintenance keeps the flat from being allotted.
                    String note = !status.isEmpty() ? status : who;
                    if (note.isEmpty() || note.toLowerCase(Locale.ROOT).startsWith("vacant")) {
                        out.add(line(r, key, "skipped", "No employee code and the flat is vacant: nothing to record."));
                    } else {
                        plan.add(map("block", true, "flatId", flatId, "note", note.length() > 100 ? note.substring(0, 100) : note));
                        out.add(line(r, key, "ok", "No employee code: the flat will be marked not available (" + note + ")."));
                    }
                    continue;
                }
                String vacantText = r.getOrDefault("vacant date", "");
                boolean vacated = !vacantText.isEmpty() || status.equalsIgnoreCase("vacated");
                String warn = "";
                LocalDate booking = null;
                try { booking = date(need(r, "booking date"), "Booking Date"); } catch (RuntimeException e) { warn = " Booking date missing or unreadable: saved without a date."; }
                LocalDate vacant = null;
                if (vacated) {
                    vacant = date(need(r, "vacant date"), "Vacant Date");
                    if (booking != null && vacant.isBefore(booking)) throw fail(400, "Vacant Date is before Booking Date.");
                }
                if (count(c, "SELECT COUNT(*) FROM user WHERE emp_code = ? AND COALESCE(is_deleted, 0) = 0", emp) < 1) warn += " Not a portal user yet.";
                String booked = booking == null ? null : booking.format(DMY);
                if (count(c, "SELECT COUNT(*) FROM accommodation_allotment WHERE emp_code = ? AND flat_fk_id = ? AND COALESCE(booking_date, '') = ? AND COALESCE(is_deleted, 0) = 0", emp, flatId, booked == null ? "" : booked) > 0)
                    throw fail(409, "This allotment is already recorded.");
                String occ = occupancyOf(r);
                if (!vacated) {
                    if (!emps.add(emp.toLowerCase(Locale.ROOT))) throw fail(409, "Employee " + emp + " has two Allotted rows in this file.");
                    if (Allotments.active(c, emp)) throw fail(409, "Employee " + emp + " already holds a quarter. Vacate it first.");
                    String why = fullReason(c, flatId, occ, planned.getOrDefault(flatId, 0));
                    if (why != null) throw fail(409, why);
                    planned.merge(flatId, 1, Integer::sum);
                }
                plan.add(map("emp", emp, "vacated", vacated, "booking", booked, "vacant", vacant == null ? null : vacant.format(DMY), "flatId", flatId, "floorId", flat.get("floorId"),
                        "towerId", flat.get("towerId"), "subId", flat.get("subId"), "accId", flat.get("accId"), "occ", occ == null ? "" : occ));
                out.add(line(r, key, "ok", (vacated ? "Will record a past allotment (vacated " + vacant.format(DMY) + ")." : "Will allot the flat" + (booked == null ? "." : " from " + booked + ".")) + warn));
            } catch (RuntimeException e) {
                out.add(line(r, key, "error", e.getMessage()));
                bad++;
            }
        }
        if (!confirm || plan.isEmpty()) return report(confirm, false, out, bad);
        c.setAutoCommit(false);
        try {
            Set<Integer> blocked = new HashSet<>();
            for (Map<String, Object> a : plan) {
                int flatId = (Integer) a.get("flatId");
                if (a.containsKey("block")) {
                    update(c, "UPDATE flat SET isBooked = 1, description = LEFT(CONCAT_WS(' - ', NULLIF(description, ''), ?), 255) WHERE flat_pk_id = ? AND COALESCE(isBooked, 0) = 0", a.get("note"), flatId);
                    blocked.add(flatId);   // a later row for this flat in the same file is not "taken by someone else"
                    continue;
                }
                boolean vacated = (Boolean) a.get("vacated");
                if (!vacated && !blocked.contains(flatId)) {
                    one(c, "SELECT flat_pk_id FROM flat WHERE flat_pk_id = ? FOR UPDATE", flatId);
                    if (fullReason(c, flatId, (String) a.get("occ"), 0) != null)
                        throw fail(409, "Flat " + flatId + " was taken while importing. Nothing was saved; run the preview again.");
                }
                insert(c, "INSERT INTO accommodation_allotment (booked_by, booking_date, flat_fk_id, user_fk_id, accommodation_fk_id, floo_fk_id, is_deleted, "
                        + "sub_accommodation_fk_id, tower_fk_id, emp_code, is_allocated, vacant_date) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                        p.userId(), a.get("booking"), flatId, null, a.get("accId"), a.get("floorId"), 0, a.get("subId"), a.get("towerId"), a.get("emp"), vacated ? 1 : 0, a.get("vacant"));
                if (!vacated) {
                    update(c, "UPDATE flat SET isBooked = 1 WHERE flat_pk_id = ?", flatId);
                    if (!"".equals(a.get("occ"))) update(c, "UPDATE flat SET occupancy = ? WHERE flat_pk_id = ?", a.get("occ"), flatId);
                }
            }
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
        for (Map<String, Object> o : out) if ("ok".equals(o.get("action"))) o.put("action", "applied");
        return report(true, true, out, bad);
    }

    // ------------------------------------------------------------------ structure (accommodation > sub accommodation > tower > floor > flat)

    private static String place(Map<String, String> r, String col) {
        String v = need(r, col);
        if (v.length() > 100 || v.chars().anyMatch(Character::isISOControl)) throw fail(400, "\"" + col + "\" must be plain text of up to 100 characters.");
        return v;
    }

    /**
     * Creates the missing levels of the hierarchy and the flat. Existing accommodation, sub accommodation, tower and floor (same name under the
     * same parent) are reused; a flat that already exists in the same place is left untouched; a flat name used anywhere else is rejected
     * (names must stay unique because assets and allotments find a flat by name). New flats are vacant ({@code isBooked = 0}).
     * The mapping tables store ids as text, exactly as the existing rows do.
     */
    private Object structure(Connection c, List<Map<String, String>> sheet, boolean confirm) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Map<String, String>> plan = new ArrayList<>();
        Set<String> flatNames = new HashSet<>(), willCreate = new HashSet<>();
        int bad = 0;
        for (Map<String, String> r : sheet) {
            String key = r.getOrDefault("tower", "") + " / " + r.getOrDefault("flat name", "");
            try {
                if (example(r)) throw fail(400, "This is the example row. Delete it.");
                String t = place(r, "tower"), f = place(r, "floor"), n = place(r, "flat name").replaceAll("\\s*-\\s*", "-");   // "A1- 001" -> "A1-001"
                // Blank Accommodation Type: the colony already in the portal. Blank Sub Accommodation: the one that already holds a tower of this name, else "Unassigned".
                String a = r.getOrDefault("accommodation type", ""), s = r.getOrDefault("sub accommodation", "");
                if (a.isEmpty()) {
                    Map<String, Object> d = one(c, "SELECT accommodation_name AS name FROM accommodation WHERE COALESCE(is_deleted, 0) = 0 ORDER BY accommodation_pk_id LIMIT 1");
                    a = d == null ? "Colony" : (String) d.get("name");
                } else a = place(r, "accommodation type");
                if (s.isEmpty()) {
                    Map<String, Object> d = one(c, "SELECT sa.sub_accommodation_name AS name FROM tower tw JOIN sub_acco_tower_map m ON m.tower_fk_id = CAST(tw.tower_pk_id AS CHAR) "
                            + "JOIN sub_accommodation sa ON sa.sub_accommodation_pk_id = CAST(m.sub_accommodation_fk_id AS UNSIGNED) "
                            + "WHERE LOWER(TRIM(tw.tower_name)) = ? AND tw.isDeleted = 0 AND COALESCE(sa.is_deleted, 0) = 0 ORDER BY sa.sub_accommodation_pk_id LIMIT 1", t.toLowerCase(Locale.ROOT));
                    s = d == null ? "Unassigned" : (String) d.get("name");
                } else s = place(r, "sub accommodation");
                String desc = r.getOrDefault("description", ""), rent = r.getOrDefault("rent", ""), area = r.getOrDefault("built-up area", "");
                String year = r.getOrDefault("year of construction", ""), civil = r.getOrDefault("civil in-charge", "");
                if (desc.length() > 255 || civil.length() > 255) throw fail(400, "Description and Civil In-charge are limited to 255 characters.");
                if (!rent.isEmpty() && !rent.matches("\\d{1,9}(\\.\\d{1,2})?")) throw fail(400, "Rent must be a number.");
                if (!area.isEmpty() && !area.matches("\\d{1,9}(\\.\\d{1,2})?")) throw fail(400, "Built-up Area must be a number.");
                if (!year.isEmpty() && !year.matches("(19|20)\\d{2}(\\.0+)?")) throw fail(400, "Year of Construction must be a 4-digit year.");
                if (!flatNames.add(n.toLowerCase(Locale.ROOT))) throw fail(409, "Flat name " + n + " appears twice in this file.");
                Integer acc = find(c, null, a, "accommodation");
                Integer sub = acc == null ? null : find(c, acc, s, "sub");
                Integer tow = sub == null ? null : find(c, sub, t, "tower");
                Integer flo = tow == null ? null : find(c, tow, f, "floor");
                Integer flat = flo == null ? null : find(c, flo, n, "flat");
                if (flat != null) {
                    out.add(line(r, key, "ok", "Already exists in this place; nothing will change."));
                    continue;
                }
                if (count(c, "SELECT COUNT(*) FROM flat WHERE LOWER(TRIM(flat_name)) = ? AND isDeleted = 0", n.toLowerCase(Locale.ROOT)) > 0)
                    throw fail(409, "A flat called " + n + " already exists in another place. Flat names must be unique.");
                List<String> made = new ArrayList<>();
                String path = a.toLowerCase(Locale.ROOT);
                if (acc == null && willCreate.add(path)) made.add("accommodation " + a);
                path += "|" + s.toLowerCase(Locale.ROOT);
                if (sub == null && willCreate.add(path)) made.add("sub accommodation " + s);
                path += "|" + t.toLowerCase(Locale.ROOT);
                if (tow == null && willCreate.add(path)) made.add("tower " + t);
                path += "|" + f.toLowerCase(Locale.ROOT);
                if (flo == null && willCreate.add(path)) made.add("floor " + f);
                made.add("flat " + n);
                Map<String, String> p = new HashMap<>();
                p.put("a", a); p.put("s", s); p.put("t", t); p.put("f", f); p.put("n", n);
                p.put("desc", desc.isEmpty() ? s : desc); p.put("rent", rent); p.put("area", area.replaceAll("\\.0+$", ""));
                p.put("year", year.replaceAll("\\.0+$", "")); p.put("civil", civil); p.put("occ", occupancyOf(r));
                plan.add(p);
                out.add(line(r, key, "ok", "Will create " + String.join(", ", made) + "."));
            } catch (RuntimeException e) {
                out.add(line(r, key, "error", e.getMessage()));
                bad++;
            }
        }
        if (!confirm || plan.isEmpty()) return report(confirm, false, out, bad);
        c.setAutoCommit(false);
        try {
            Map<String, Integer> cache = new HashMap<>();
            for (Map<String, String> p : plan) {
                String ka = p.get("a").toLowerCase(Locale.ROOT), ks = ka + "|" + p.get("s").toLowerCase(Locale.ROOT), kt = ks + "|" + p.get("t").toLowerCase(Locale.ROOT), kf = kt + "|" + p.get("f").toLowerCase(Locale.ROOT);
                int acc = ensure(c, cache, ka, null, p.get("a"), "accommodation");
                int sub = ensure(c, cache, ks, acc, p.get("s"), "sub");
                int tow = ensure(c, cache, kt, sub, p.get("t"), "tower");
                int flo = ensure(c, cache, kf, tow, p.get("f"), "floor");
                if (find(c, flo, p.get("n"), "flat") != null) continue;
                int id = insert(c, "INSERT INTO flat (description, flat_name, isDeleted, rent, buildup_area, isBooked, year_costruction, incharge_civil, occupancy) VALUES (?,?,0,?,?,0,?,?,?)",
                        p.get("desc"), p.get("n"), blank(p.get("rent")), blank(p.get("area")), blank(p.get("year")), blank(p.get("civil")), p.get("occ"));
                if (id < 1) throw new SQLException("Flat insert returned no key");
                update(c, "INSERT INTO floor_flat_map (floor_fk_id, flat_fk_id) VALUES (?, ?)", String.valueOf(flo), String.valueOf(id));
            }
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
        for (Map<String, Object> o : out) if ("ok".equals(o.get("action"))) o.put("action", "applied");
        return report(true, true, out, bad);
    }

    private static String blank(String v) { return v == null || v.isEmpty() ? null : v; }

    /** Id of the live level-{@code kind} row called {@code name} under {@code parent} (null parent = top level), or null. */
    private static Integer find(Connection c, Integer parent, String name, String kind) throws SQLException {
        String sql, p = parent == null ? null : String.valueOf(parent), n = name.toLowerCase(Locale.ROOT);
        switch (kind) {
            case "accommodation": sql = "SELECT accommodation_pk_id AS id FROM accommodation WHERE LOWER(TRIM(accommodation_name)) = ? AND COALESCE(is_deleted, 0) = 0 ORDER BY 1 LIMIT 1"; break;
            case "sub": sql = "SELECT s.sub_accommodation_pk_id AS id FROM sub_accommodation s JOIN acco_sub_acco_map m ON m.sub_accommodation_fk_id = CAST(s.sub_accommodation_pk_id AS CHAR) "
                    + "WHERE m.accommodation_fk_id = ? AND LOWER(TRIM(s.sub_accommodation_name)) = ? AND COALESCE(s.is_deleted, 0) = 0 ORDER BY 1 LIMIT 1"; break;
            case "tower": sql = "SELECT t.tower_pk_id AS id FROM tower t JOIN sub_acco_tower_map m ON m.tower_fk_id = CAST(t.tower_pk_id AS CHAR) "
                    + "WHERE m.sub_accommodation_fk_id = ? AND LOWER(TRIM(t.tower_name)) = ? AND t.isDeleted = 0 ORDER BY 1 LIMIT 1"; break;
            case "floor": sql = "SELECT fl.floor_pk_id AS id FROM floor fl JOIN tower_floor_map m ON m.floor_fk_id = CAST(fl.floor_pk_id AS CHAR) "
                    + "WHERE m.tower_fk_id = ? AND LOWER(TRIM(fl.floor_name)) = ? AND fl.isDeleted = 0 ORDER BY 1 LIMIT 1"; break;
            default: sql = "SELECT f.flat_pk_id AS id FROM flat f JOIN floor_flat_map m ON m.flat_fk_id = CAST(f.flat_pk_id AS CHAR) "
                    + "WHERE m.floor_fk_id = ? AND LOWER(TRIM(f.flat_name)) = ? AND f.isDeleted = 0 ORDER BY 1 LIMIT 1";
        }
        Map<String, Object> row = p == null ? one(c, sql, n) : one(c, sql, p, n);
        return row == null ? null : ((Number) row.get("id")).intValue();
    }

    /** Reuses the level row (found, or made earlier in this import) or creates it and its parent link. */
    private static int ensure(Connection c, Map<String, Integer> cache, String key, Integer parent, String name, String kind) throws SQLException {
        Integer id = cache.get(key);
        if (id == null) id = find(c, parent, name, kind);
        if (id == null) {
            String par = parent == null ? null : String.valueOf(parent);
            switch (kind) {
                case "accommodation": id = insert(c, "INSERT INTO accommodation (accommodation_name, is_deleted) VALUES (?, 0)", name); break;
                case "sub":
                    id = insert(c, "INSERT INTO sub_accommodation (sub_accommodation_name, is_deleted) VALUES (?, 0)", name);
                    update(c, "INSERT INTO acco_sub_acco_map (accommodation_fk_id, sub_accommodation_fk_id) VALUES (?, ?)", par, String.valueOf(id)); break;
                case "tower":
                    id = insert(c, "INSERT INTO tower (tower_name, isDeleted) VALUES (?, 0)", name);
                    update(c, "INSERT INTO sub_acco_tower_map (sub_accommodation_fk_id, tower_fk_id) VALUES (?, ?)", par, String.valueOf(id)); break;
                default:
                    id = insert(c, "INSERT INTO floor (floor_name, isDeleted) VALUES (?, 0)", name);
                    update(c, "INSERT INTO tower_floor_map (tower_fk_id, floor_fk_id) VALUES (?, ?)", par, String.valueOf(id));
            }
            if (id < 1) throw new SQLException("Insert returned no key");
        }
        cache.put(key, id);
        return id;
    }

    // ------------------------------------------------------------------ engineers

    private Object engineers(Connection c, List<Map<String, String>> sheet, boolean confirm) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        List<String[]> plan = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int bad = 0;
        for (Map<String, String> r : sheet) {
            String key = r.getOrDefault("name", "");
            try {
                if (example(r)) throw fail(400, "This is the example row. Delete it.");
                String name = need(r, "name"), email = r.getOrDefault("email", ""), contact = r.getOrDefault("contact", "");
                if (name.length() > 255) throw fail(400, "Name is limited to 255 characters.");
                if (!email.isEmpty() && !email.matches(com.jindal.portal.api.UserOps.EMAIL_RE)) throw fail(400, "Email is not valid.");
                String sig = name.toLowerCase(Locale.ROOT) + "|" + email.toLowerCase(Locale.ROOT) + "|" + contact;
                if (!seen.add(sig) || count(c, "SELECT COUNT(*) FROM engineer WHERE COALESCE(is_Deleted,0)=0 AND LOWER(TRIM(engineer_name)) = LOWER(?) AND COALESCE(engineer_email,'') = ? AND COALESCE(engineer_contact,'') = ?", name, email, contact) > 0)
                    throw fail(409, "This engineer is already recorded.");
                plan.add(new String[]{name, r.getOrDefault("department", ""), r.getOrDefault("designation", ""), r.getOrDefault("location", ""), email, contact, r.getOrDefault("company", "")});
                out.add(line(r, key, "ok", "Will add this engineer."));
            } catch (RuntimeException e) { out.add(line(r, key, "error", e.getMessage())); bad++; }
        }
        if (!confirm || plan.isEmpty()) return report(confirm, false, out, bad);
        c.setAutoCommit(false);
        try {
            for (String[] p : plan)
                update(c, "INSERT INTO engineer (engineer_name, engineer_dept, engineer_desg, engineer_loc, engineer_email, engineer_contact, engineer_comp, is_Deleted) VALUES (?,?,?,?,?,?,?,0)",
                        p[0], blankNull(p[1]), blankNull(p[2]), blankNull(p[3]), blankNull(p[4]), blankNull(p[5]), blankNull(p[6]));
            c.commit();
        } catch (RuntimeException | SQLException e) { c.rollback(); throw e; }
        return report(true, true, out, bad);
    }

    private static String blankNull(String s) { return s == null || s.isEmpty() ? null : s; }

    // ------------------------------------------------------------------ master lists (department, designation, company, location)

    private Object masters(Connection c, List<Map<String, String>> sheet, boolean confirm) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        List<String[]> plan = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int bad = 0;
        for (Map<String, String> r : sheet) {
            String key = r.getOrDefault("type", "") + " / " + r.getOrDefault("name", "");
            try {
                if (example(r)) throw fail(400, "This is the example row. Delete it.");
                String type = need(r, "type").toLowerCase(Locale.ROOT), name = need(r, "name");
                String[] t = MasterServlet.TYPES.get(type);
                if (t == null) throw fail(400, "type must be department, designation, company or location.");
                if (name.length() > 255) throw fail(400, "Name is limited to 255 characters.");
                String desc = r.getOrDefault("description", "");
                if (desc.length() > 255) throw fail(400, "Description is limited to 255 characters.");
                if (!seen.add(type + "|" + name.toLowerCase(Locale.ROOT))
                        || count(c, "SELECT COUNT(*) FROM " + t[0] + " WHERE COALESCE(" + t[4] + ", 0) = 0 AND LOWER(TRIM(" + t[2] + ")) = LOWER(?)", name) > 0)
                    throw fail(409, "\"" + name + "\" already exists.");
                plan.add(new String[]{type, name, desc});
                out.add(line(r, key, "ok", "Will add."));
            } catch (RuntimeException e) { out.add(line(r, key, "error", e.getMessage())); bad++; }
        }
        if (!confirm || plan.isEmpty()) return report(confirm, false, out, bad);
        c.setAutoCommit(false);
        try {
            for (String[] p : plan) {
                String[] t = MasterServlet.TYPES.get(p[0]);
                if (t[3] == null) update(c, "INSERT INTO " + t[0] + " (" + t[2] + ", " + t[4] + ") VALUES (?, 0)", p[1]);
                else update(c, "INSERT INTO " + t[0] + " (" + t[2] + ", " + t[3] + ", " + t[4] + ") VALUES (?, ?, 0)", p[1], blankNull(p[2]));
            }
            c.commit();
        } catch (RuntimeException | SQLException e) { c.rollback(); throw e; }
        return report(true, true, out, bad);
    }

    private static final Map<String, String> CSV_TEMPLATES = Map.of(
            "engineers", "Name,Department,Designation,Location,Company,Email,Contact\r\nEXAMPLE Asha Verma,Electrical,Engineer,Angul,JSPL,asha@example.com,9876543210\r\n",
            "masters", "Type,Name,Description\r\nEXAMPLE department,Maintenance,\r\n");

    // ------------------------------------------------------------------ assets

    private Object assets(Connection c, List<Map<String, String>> sheet, boolean confirm) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Map<String, Object>> plan = new ArrayList<>();
        Set<String> pairs = new HashSet<>(), newCodes = new HashSet<>();
        Map<String, String> made = new HashMap<>();   // asset name -> code made up for it in this file
        int[] nextNo = { ((Number) one(c, "SELECT COALESCE(MAX(CAST(SUBSTRING(asset_code, 5) AS UNSIGNED)), 0) AS n FROM asset WHERE asset_code REGEXP '^AST-[0-9]+$'").get("n")).intValue() };
        int bad = 0;
        for (Map<String, String> r : sheet) {
            String key = r.getOrDefault("asset code", "") + (r.getOrDefault("flat name", "").isEmpty() ? "" : " / " + r.get("flat name"));
            try {
                if (example(r)) throw fail(400, "This is the example row. Delete it.");
                String name = need(r, "asset name");
                String code = r.getOrDefault("asset code", "");
                if (code.isEmpty()) {
                    // No code: reuse the code of the asset with this name, else make AST-001, AST-002, ... (so the same sheet imported twice adds nothing twice)
                    Map<String, Object> same = one(c, "SELECT asset_code AS code FROM asset WHERE LOWER(TRIM(asset_name)) = LOWER(?) AND COALESCE(is_deleted, 0) = 0 AND COALESCE(asset_code, '') <> '' LIMIT 1", name);
                    code = same != null ? (String) same.get("code") : made.computeIfAbsent(name.toLowerCase(Locale.ROOT), k -> String.format("AST-%03d", ++nextNo[0]));
                }
                if (!code.matches("[A-Za-z0-9._\\- /]{1,60}")) throw fail(400, "Asset code may contain letters, digits, space, dot, dash, slash and underscore (up to 60).");
                String desc = r.getOrDefault("description", ""), unit = r.getOrDefault("unit type", "");
                if (name.length() > 255 || desc.length() > 255 || unit.length() > 255) throw fail(400, "Name, description and unit type are limited to 255 characters.");
                // Category is optional; when given it must be one of the existing ones.
                String catName = r.getOrDefault("category", "");
                Map<String, Object> cat = catName.isEmpty() ? null : one(c, "SELECT asset_category_pk_id AS id FROM asset_category WHERE LOWER(TRIM(asset_category_name)) = ? AND COALESCE(is_deleted, 0) = 0", catName.toLowerCase(Locale.ROOT));
                if (!catName.isEmpty() && cat == null) throw fail(400, "Category must be one of Electrical, Carpentry, Plumbing, Civil.");
                Map<String, Object> existing = one(c, "SELECT asset_Pk_Id AS id FROM asset WHERE LOWER(TRIM(asset_code)) = LOWER(?) AND COALESCE(is_deleted, 0) = 0 LIMIT 1", code);
                String flatName = r.getOrDefault("flat name", ""), qtyText = r.getOrDefault("quantity", "");
                Integer flatId = null;
                int qty = 1;
                if (!flatName.isEmpty()) {
                    List<Map<String, Object>> f = rows(c, "SELECT flat_pk_id AS id FROM flat WHERE REPLACE(LOWER(TRIM(flat_name)), ' ', '') = ? AND isDeleted = 0 LIMIT 2", flatKey(flatName));
                    if (f.isEmpty()) throw fail(404, "Flat \"" + flatName + "\" was not found.");
                    if (f.size() > 1) throw fail(409, "More than one flat is called \"" + flatName + "\".");
                    flatId = ((Number) f.get(0).get("id")).intValue();
                    if (!qtyText.isEmpty()) {
                        qty = 0;
                        for (String part : qtyText.split("\\+")) {   // "1+1" = 2
                            if (!part.trim().matches("\\d{1,4}(\\.0+)?")) throw fail(400, "Quantity must be a whole number from 1 to 9999 (or numbers added with +, like 1+1).");
                            qty += Integer.parseInt(part.trim().replaceAll("\\..*", ""));
                        }
                        if (qty < 1 || qty > 9999) throw fail(400, "Quantity must be from 1 to 9999.");
                    }
                    if (!pairs.add(code.toLowerCase(Locale.ROOT) + "|" + flatId)) throw fail(409, "This asset and flat appear twice in this file.");
                } else if (!qtyText.isEmpty()) throw fail(400, "Quantity needs a Flat Name.");
                boolean isNew = existing == null && newCodes.add(code.toLowerCase(Locale.ROOT));
                plan.add(map("code", code, "name", name, "desc", desc, "unit", unit, "cat", cat == null ? null : cat.get("id"), "flatId", flatId, "qty", qty));
                out.add(line(r, key, "ok", (existing != null || !isNew ? "Asset exists" + (existing != null ? " (name, description and unit type will be updated)" : " (added earlier in this file)") : "Will add the asset")
                        + (flatId != null ? "; link to flat " + flatName + " x" + qty : "") + "."));
            } catch (RuntimeException e) {
                out.add(line(r, key, "error", e.getMessage()));
                bad++;
            }
        }
        if (!confirm || plan.isEmpty()) return report(confirm, false, out, bad);
        c.setAutoCommit(false);
        try {
            Map<String, Integer> ids = new HashMap<>();
            for (Map<String, Object> a : plan) {
                String code = (String) a.get("code"), lc = code.toLowerCase(Locale.ROOT);
                Integer id = ids.get(lc);
                if (id == null) {
                    Map<String, Object> ex = one(c, "SELECT asset_Pk_Id AS id FROM asset WHERE LOWER(TRIM(asset_code)) = LOWER(?) AND COALESCE(is_deleted, 0) = 0 LIMIT 1", code);
                    if (ex != null) {
                        id = ((Number) ex.get("id")).intValue();
                        update(c, "UPDATE asset SET asset_name = ?, description = ?, asset_UnitType = COALESCE(NULLIF(?, ''), asset_UnitType) WHERE asset_Pk_Id = ?", a.get("name"), a.get("desc"), a.get("unit"), id);
                    } else {
                        id = insert(c, "INSERT INTO asset (asset_code, asset_name, description, asset_UnitType, is_deleted) VALUES (?,?,?,?,0)", code, a.get("name"), a.get("desc"), ((String) a.get("unit")).isEmpty() ? "Nos" : a.get("unit"));
                        if (id < 1) throw new SQLException("Asset insert returned no key");
                        if (a.get("cat") != null) update(c, "INSERT INTO asset_category_map (asset_category_fk_id, asset_fk_id) VALUES (?, ?)", String.valueOf(a.get("cat")), String.valueOf(id));
                    }
                    ids.put(lc, id);
                }
                if (a.get("flatId") != null) {
                    String flat = String.valueOf(a.get("flatId")), asset = String.valueOf(id);
                    if (update(c, "UPDATE flat_asset_map SET asset_quantity = ? WHERE asset_fk_id = ? AND flat_fk_id = ?", a.get("qty"), asset, flat) == 0) {
                        update(c, "INSERT INTO flat_asset_map (asset_fk_id, flat_fk_id, asset_cat_fk_id, asset_quantity) VALUES (?,?,?,?)", asset, flat, a.get("cat") == null ? null : String.valueOf(a.get("cat")), a.get("qty"));
                    }
                }
            }
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
        for (Map<String, Object> o : out) if ("ok".equals(o.get("action"))) o.put("action", "applied");
        return report(true, true, out, bad);
    }
}
