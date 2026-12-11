package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import com.jindal.portal.api.Notifier;
import com.jindal.portal.api.Scope;
import com.jindal.portal.security.Principal;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.servlet.annotation.MultipartConfig;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Complaint / maintenance service requests ({@code complaint}). Status codes from
 * {@code common_constant}: 7 Pending, 9 Assign Engineer, 3 Solved. Priority levels 17/18/19
 * (Low/Medium/High), nature 20-22, work progress ("ComplaintStatus") 23-27.
 * The complaint text is stored in {@code remark}.
 */
@WebServlet(name = "ComplaintServlet", urlPatterns = {"/api/complaints", "/api/complaints/*"})
@MultipartConfig(maxFileSize = 5 * 1024 * 1024, maxRequestSize = 12 * 1024 * 1024)
public class ComplaintServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;
    static final int SOLVED = 3, PENDING = 7, ASSIGNED = 9, COMPLETED = 23, IN_PROCESS = 24, REJECTED = 28;
    /** Work-progress statuses that need a promised completion date: Under Observation, Customer Not Available, Material Not Available. */
    private static final int DATE_FROM = 25, DATE_TO = 27;
    private static final int MAX_IMPORT_ROWS = 500;
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd-MM-uuuu").withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private static final DateTimeFormatter DMY_SLASH = DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(java.time.format.ResolverStyle.STRICT);
    /** Turn-around time in days: raised to solved for a solved complaint, raised to today for an open one. */
    private static final String TAT = "DATEDIFF(CASE WHEN a.status = 3 AND " + dateExpr("a.complaint_solved_date") + " IS NOT NULL THEN " + dateExpr("a.complaint_solved_date")
            + " ELSE CURDATE() END, " + dateExpr("a.complaint_date") + ")";
    private static volatile boolean expectedColumn;

    /** True once complaint.expected_date exists (checked until found, so running the ALTER needs no restart). */
    static boolean hasExpected(Connection c) throws SQLException {
        if (expectedColumn) return true;
        return expectedColumn = count(c, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'complaint' AND COLUMN_NAME = 'expected_date'") > 0;
    }

    static String expectedSelect(Connection c) throws SQLException { return hasExpected(c) ? "DATE_FORMAT(a.expected_date, '%d/%m/%Y')" : "NULL"; }

    /** Parses yyyy-mm-dd, dd-mm-yyyy or dd/mm/yyyy; null for blank. Past dates are refused. */
    private static LocalDate futureDate(String v) {
        v = v == null ? "" : v.trim();
        if (v.isEmpty()) return null;
        LocalDate d = null;
        for (DateTimeFormatter f : new DateTimeFormatter[]{ISO, DMY, DMY_SLASH}) {
            try { d = LocalDate.parse(v, f); break; } catch (DateTimeParseException ignored) { /* try next format */ }
        }
        if (d == null) throw fail(400, "Expected date must be a date as yyyy-mm-dd.");
        if (d.isBefore(LocalDate.now())) throw fail(400, "Expected date cannot be in the past.");
        return d;
    }

    static final String FROM = " FROM complaint a" + Scope.userJoin("u", "a.emp_code")
            + " LEFT JOIN common_constant cc ON cc.common_constant_id = a.status"
            + " LEFT JOIN common_constant pr ON pr.common_constant_id = a.priority_level"
            + " LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id"
            + " LEFT JOIN tower t ON t.tower_pk_id = a.tower_fk_id"
            + " LEFT JOIN asset_category ac ON ac.asset_category_pk_id = a.asset_category_fk_id"
            + " LEFT JOIN enggsubcategory sc ON sc.enggSubCategory_pk_id = a.eng_sub_category_fk_id"
            + " LEFT JOIN engineer e ON e.engineer_pk_id = a.engineer_fk_id"
            + " WHERE a.isDeleted = 0";

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            String path = request.getPathInfo();
            if ("/form".equals(path)) return form(c, p);
            if ("/export".equals(path)) { admin(p); UserAdminServlet.csv(response, "complaints-export.csv", export(c, p, request)); return null; }
            if ("/template".equals(path)) { admin(p); UserAdminServlet.csv(response, "complaints-template.csv", template()); return null; }
            int id = pathId(request);
            if (id > 0) return detail(c, p, id);
            if (path == null || "/".equals(path)) return list(c, p, request);
            throw fail(404, "Unknown complaint endpoint.");
        });
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            int id = intParam(request, "id", 0);
            switch (param(request, "action")) {
                case "assign": return assign(c, p, id, intParam(request, "engineerId", 0), param(request, "expectedDate"));
                case "attach": return attach(c, p, request, id);
                case "reject": return reject(c, p, id, text(request, "comments", "Reason", 255, true));
                case "progress": return progress(c, p, id, intParam(request, "progressStatus", 0), text(request, "comments", "Comments", 255, false), param(request, "expectedDate"));
                case "csv-preview": admin(p); return importCsv(c, p, request, false);
                case "csv-confirm": admin(p); return importCsv(c, p, request, true);
                case "resolve": return resolve(c, p, id, text(request, "comments", "Resolution comments", 255, false), request);
                case "":
                case "submit": return submit(c, p, request);
                default: throw fail(400, "Unsupported action.");
            }
        });
    }

    private static void admin(Principal p) { if (!p.isAdmin()) throw fail(403, "Super Admin access is required."); }

    /** Scope plus the status / category / search filters of a register request. */
    private static final class Filter { Scope scope; StringBuilder where; List<Object> params; }

    private static Filter filter(Principal p, HttpServletRequest request) {
        Filter f = new Filter();
        Scope scope = Scope.resolve(p, param(request, "view"), "a", null, true);
        StringBuilder where = new StringBuilder(scope.sql);
        List<Object> params = new ArrayList<>(scope.params);
        List<Integer> statuses = statusList(request);
        if (!statuses.isEmpty()) {
            where.append(" AND a.status IN (").append(placeholders(statuses.size())).append(")");
            params.addAll(statuses);
        }
        int category = intParam(request, "category", 0);
        if (category > 0) { where.append(" AND a.asset_category_fk_id = ?"); params.add(category); }
        String q = param(request, "q");
        if (!q.isEmpty()) {
            where.append(" AND (CAST(a.complaint_pk_id AS CHAR) LIKE ? OR CONCAT('CMP', a.complaint_pk_id) LIKE ? OR a.emp_code LIKE ? OR a.complaint_by LIKE ? OR ")
                 .append(Scope.nameExpr("u")).append(" LIKE ? OR f.flat_name LIKE ? OR a.remark LIKE ? OR e.engineer_name LIKE ? OR sc.enggSubCategory_name LIKE ?)");
            for (int i = 0; i < 9; i++) params.add(like(q));
        }
        f.scope = scope; f.where = where; f.params = params;
        return f;
    }

    private Object list(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        Filter f = filter(p, request);
        Scope scope = f.scope;
        StringBuilder where = f.where;
        List<Object> params = f.params;
        int total = count(c, "SELECT COUNT(*)" + FROM + where, params);
        String sort;
        switch (param(request, "sort")) {
            case "tat": sort = TAT; break;
            case "date": sort = dateExpr("a.complaint_date"); break;
            case "employee": sort = "a.emp_code"; break;
            case "status": sort = "a.status"; break;
            case "priority": sort = "a.priority_level"; break;
            default: sort = "a.complaint_pk_id";
        }
        String dir = "asc".equals(param(request, "dir")) ? " ASC" : " DESC";
        int page = page(request), size = pageSize(request);
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add((page - 1) * size);
        List<Map<String, Object>> rows = rows(c, "SELECT a.complaint_pk_id AS id, CONCAT('CMP', a.complaint_pk_id) AS requestCode, a.emp_code AS employeeCode, "
                + Scope.nameExpr("u") + " AS employeeName, a.complaint_by AS email, a.complaint_date AS requestDate, f.flat_name AS flat, t.tower_name AS tower, "
                + "ac.asset_category_name AS category, sc.enggSubCategory_name AS subcategory, COALESCE(NULLIF(a.remark, ''), a.description, a.complaint_for) AS description, "
                + "e.engineer_name AS engineer, e.engineer_contact AS engineerContact, a.status AS statusCode, cc.common_constant_name AS status, "
                + "pr.common_constant_name AS priority, a.complaint_solved_date AS solvedDate, "
                + "(SELECT h.assigned_date FROM engineer_history h WHERE h.complaint_id = a.complaint_pk_id ORDER BY h.eng_history_pk_id DESC LIMIT 1) AS assignedDate, "
                + TAT + " AS tatDays, " + expectedSelect(c) + " AS expectedDate"
                + FROM + where + " ORDER BY " + sort + dir + ", a.complaint_pk_id DESC LIMIT ? OFFSET ?", pageParams);
        Map<String, Object> out = paged(rows, total, page, size, scope.view);
        out.put("views", Scope.views(p, true));
        return out;
    }

    /** Returns the first view under which the complaint is visible, or null. */
    private static String visibleView(Connection c, Principal p, int id) throws SQLException {
        for (String view : Scope.views(p, true)) {
            Scope scope = Scope.resolve(p, view, "a", null, true);
            List<Object> params = new ArrayList<>(scope.params);
            params.add(0, id);
            if (count(c, "SELECT COUNT(*) FROM complaint a WHERE a.complaint_pk_id = ? AND a.isDeleted = 0" + scope.sql, params) == 1) return view;
        }
        return null;
    }

    /** Operators may act on a complaint: Super Admin, or Helpdesk holding the task for a mapped category. */
    private static boolean canOperate(Connection c, Principal p, int id, int task) throws SQLException {
        if (p.isAdmin()) return true;
        if (!p.helpdeskCan(task) || !p.isHelpdesk()) return false;
        Scope scope = Scope.resolve(p, "category", "a", null, true);
        List<Object> params = new ArrayList<>(scope.params);
        params.add(0, id);
        return count(c, "SELECT COUNT(*) FROM complaint a WHERE a.complaint_pk_id = ? AND a.isDeleted = 0" + scope.sql, params) == 1;
    }

    private Object detail(Connection c, Principal p, int id) throws SQLException {
        String view = visibleView(c, p, id);
        if (view == null) throw fail(404, "Complaint was not found or is outside your access scope.");
        Map<String, Object> row = one(c, "SELECT a.complaint_pk_id AS id, CONCAT('CMP', a.complaint_pk_id) AS requestCode, a.emp_code AS employeeCode, "
                + Scope.nameExpr("u") + " AS employeeName, COALESCE(NULLIF(a.complaint_by, ''), u.email) AS email, u.department, u.designation, "
                + "COALESCE(u.mobile, u.phone) AS contactNumber, a.complaint_date AS requestDate, "
                + "acc.accommodation_name AS accommodation, sa.sub_accommodation_name AS subAccommodation, t.tower_name AS tower, fl.floor_name AS floor, f.flat_name AS flat, "
                + "ac.asset_category_name AS category, sc.enggSubCategory_name AS subcategory, a.remark AS description, a.description AS additionalDescription, "
                + "a.complaint_for AS complaintFor, a.comments AS comments, pr.common_constant_name AS priority, nc.common_constant_name AS nature, "
                + "a.status AS statusCode, cc.common_constant_name AS status, a.complaint_status AS progressCode, ps.common_constant_name AS progress, "
                + "e.engineer_pk_id AS engineerId, e.engineer_name AS engineer, e.engineer_contact AS engineerContact, e.engineer_email AS engineerEmail, "
                + "a.complaint_solved_date AS solvedDate, " + Scope.nameExpr("cb") + " AS closedBy, a.reopen_count AS reopenCount, a.rating1 AS rating, " + TAT + " AS tatDays, " + expectedSelect(c) + " AS expectedDate, "
                + "COALESCE(NULLIF(e.engineer_desg, ''), '') AS engineerDesignation"
                + " FROM complaint a" + Scope.userJoin("u", "a.emp_code")
                + " LEFT JOIN common_constant cc ON cc.common_constant_id = a.status"
                + " LEFT JOIN common_constant pr ON pr.common_constant_id = a.priority_level"
                + " LEFT JOIN common_constant nc ON nc.common_constant_id = NULLIF(a.nature_complaint, '')"
                + " LEFT JOIN common_constant ps ON ps.common_constant_id = NULLIF(a.complaint_status, '') AND ps.type = 'ComplaintStatus'"
                + " LEFT JOIN accommodation acc ON acc.accommodation_pk_id = a.accomm_fk_id"
                + " LEFT JOIN sub_accommodation sa ON sa.sub_accommodation_pk_id = a.sub_accomm_fk_id"
                + " LEFT JOIN tower t ON t.tower_pk_id = a.tower_fk_id"
                + " LEFT JOIN floor fl ON fl.floor_pk_id = a.floor_fk_id"
                + " LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id"
                + " LEFT JOIN asset_category ac ON ac.asset_category_pk_id = a.asset_category_fk_id"
                + " LEFT JOIN enggsubcategory sc ON sc.enggSubCategory_pk_id = a.eng_sub_category_fk_id"
                + " LEFT JOIN engineer e ON e.engineer_pk_id = a.engineer_fk_id"
                + " LEFT JOIN user cb ON cb.user_pk_id = a.complaint_closed_by"
                + " WHERE a.complaint_pk_id = ?", id);
        int status = row.get("statusCode") == null ? 0 : ((Number) row.get("statusCode")).intValue();
        boolean open = status == PENDING || status == ASSIGNED;
        row.put("view", view);
        row.put("history", rows(c, "SELECT h.assigned_date AS assignedDate, e.engineer_name AS engineer, e.engineer_contact AS contact FROM engineer_history h "
                + "LEFT JOIN engineer e ON e.engineer_pk_id = h.engineer_id WHERE h.complaint_id = ? ORDER BY h.eng_history_pk_id", id));
        row.put("feedback", rows(c, "SELECT comment, rating, created_date AS createdDate FROM feedback WHERE complaint_fk_id = ? ORDER BY feedback_pk_id", id));
        row.put("documents", DocumentServlet.list(c, "complaint", id));
        row.put("notifications", Notifier.trail(c, "CMP" + id));
        boolean canAssign = open && canOperate(c, p, id, Principal.TASK_ASSIGN);
        boolean canProgress = open && canOperate(c, p, id, Principal.TASK_CHANGE_STATUS);
        boolean canResolve = open && canOperate(c, p, id, Principal.TASK_CLOSE);
        row.put("canAssign", canAssign);
        row.put("canProgress", canProgress);
        row.put("canResolve", canResolve);
        row.put("dateStatuses", Arrays.asList(25, 26, 27));
        row.put("canExpectDate", hasExpected(c));
        if (canAssign) {
            row.put("engineers", rows(c, "SELECT engineer_pk_id AS id, engineer_name AS name, engineer_desg AS designation FROM engineer WHERE COALESCE(is_Deleted, 0) = 0 ORDER BY engineer_name"));
        }
        if (canProgress) {
            row.put("progressOptions", rows(c, "SELECT common_constant_id AS id, common_constant_name AS name FROM common_constant WHERE type = 'ComplaintStatus' AND common_constant_id <> ? ORDER BY common_constant_id", COMPLETED));
        }
        return row;
    }

    private Object form(Connection c, Principal p) throws SQLException {
        if (!p.isEmployee()) throw fail(403, "ROLE_USER is required to submit a complaint.");
        Map<String, Object> allotment = allotment(c, p.employeeCode());
        return map("profile", allotment,
                "categories", rows(c, "SELECT asset_category_pk_id AS id, asset_category_name AS name FROM asset_category WHERE COALESCE(is_deleted, 0) = 0 ORDER BY asset_category_name"),
                "subcategories", rows(c, "SELECT enggSubCategory_pk_id AS id, enggSubCategory_name AS name, assetCategory_fk_id AS categoryId FROM enggsubcategory WHERE COALESCE(is_Deleted, 0) = 0 ORDER BY enggSubCategory_name"),
                "priorities", rows(c, "SELECT common_constant_id AS id, common_constant_name AS name FROM common_constant WHERE type = 'level' ORDER BY common_constant_id"));
    }

    private static Map<String, Object> allotment(Connection c, String employeeCode) throws SQLException {
        return one(c, "SELECT a.accommodation_fk_id AS accommodationId, a.sub_accommodation_fk_id AS subAccommodationId, a.tower_fk_id AS towerId, a.floo_fk_id AS floorId, "
                + "a.flat_fk_id AS flatId, acc.accommodation_name AS accommodation, sa.sub_accommodation_name AS subAccommodation, t.tower_name AS tower, "
                + "fl.floor_name AS floor, f.flat_name AS flatName FROM accommodation_allotment a "
                + "LEFT JOIN accommodation acc ON acc.accommodation_pk_id = a.accommodation_fk_id "
                + "LEFT JOIN sub_accommodation sa ON sa.sub_accommodation_pk_id = a.sub_accommodation_fk_id "
                + "LEFT JOIN tower t ON t.tower_pk_id = a.tower_fk_id LEFT JOIN floor fl ON fl.floor_pk_id = a.floo_fk_id "
                + "LEFT JOIN flat f ON f.flat_pk_id = a.flat_fk_id "
                // A quarter in force first, else the newest earlier one: a complaint from someone who has moved out stays on record against that flat.
                + "WHERE a.emp_code = ? AND COALESCE(a.is_deleted, 0) = 0 ORDER BY COALESCE(a.is_allocated, 0), a.allotment_pk_id DESC LIMIT 1", employeeCode);
    }

    /**
     * Extra WHERE clause that repeats the operator's scope inside each status UPDATE, so a complaint that left
     * the helpdesk's mapped categories between the permission check and the write is not changed.
     */
    private static String operatorScope(Principal p, List<Object> params) {
        if (p.isAdmin()) return "";
        params.addAll(p.helpdeskCategories());
        return " AND asset_category_fk_id IN (" + placeholders(p.helpdeskCategories().size()) + ")";
    }

    private static Object[] withScope(Principal p, StringBuilder sql, Object... base) {
        List<Object> params = new ArrayList<>(java.util.Arrays.asList(base));
        sql.append(operatorScope(p, params));
        return params.toArray();
    }

    private Object submit(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        if (!p.isEmployee()) throw fail(403, "ROLE_USER is required to submit a complaint.");
        int category = intParam(request, "categoryId", 0), subcategory = intParam(request, "subcategoryId", 0);
        String remarks = text(request, "remarks", "Remarks", 255, true);
        if (category < 1 || subcategory < 1) throw fail(400, "Service category and service subcategory are required.");
        if (count(c, "SELECT COUNT(*) FROM enggsubcategory WHERE enggSubCategory_pk_id = ? AND assetCategory_fk_id = ? AND COALESCE(is_Deleted, 0) = 0", subcategory, category) != 1) {
            throw fail(400, "Select a valid service category and subcategory combination.");
        }
        Integer priority = null;
        String priorityText = param(request, "priority");
        if (!priorityText.isEmpty()) {
            priority = intParam(request, "priority", 0);
            if (count(c, "SELECT COUNT(*) FROM common_constant WHERE common_constant_id = ? AND type = 'level'", priority) != 1) throw fail(400, "Select a valid priority level.");
        }
        Map<String, Object> a = allotment(c, p.employeeCode());
        if (a == null || a.get("flatId") == null) throw fail(403, "A quarter allotment (current or earlier) is required to submit a complaint.");
        // complaint is InnoDB but complaintsubcatmap is MyISAM (non-transactional, as in the original schema):
        // the map row commits immediately, so it is removed explicitly if the complaint transaction fails.
        c.setAutoCommit(false);
        int id = 0;
        boolean mapInserted = false;
        try {
            id = insert(c, "INSERT INTO complaint (complaint_by, complaint_date, isDeleted, status, remark, accomm_fk_id, flat_fk_id, floor_fk_id, tower_fk_id, "
                    + "sub_accomm_fk_id, user_fk_id, emp_code, asset_category_fk_id, eng_sub_category_fk_id, priority_level, reopen_count) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    p.email(), today(), 0, PENDING, remarks, a.get("accommodationId"), a.get("flatId"), a.get("floorId"), a.get("towerId"),
                    a.get("subAccommodationId"), p.userId(), p.employeeCode(), category, subcategory, priority, 0);
            if (id < 1) throw new SQLException("Complaint id was not generated.");
            update(c, "INSERT INTO complaintsubcatmap (asset_category_fk_id, complaint_fk_id, enggSubCategory_fk_id) VALUES (?,?,?)", category, id, subcategory);
            mapInserted = true;
            c.commit();
            Notifier.notify(c, p.employeeCode(), false, "CMP" + id, "CMP" + id + ": complaint registered",
                    "Your complaint CMP" + id + " has been registered and is Pending. An engineer will be assigned and you will be told at each step.");
            return map("success", true, "id", id, "requestCode", "CMP" + id, "status", "Pending");
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            if (mapInserted) {
                c.setAutoCommit(true);
                update(c, "DELETE FROM complaintsubcatmap WHERE complaint_fk_id = ? AND asset_category_fk_id = ? AND enggSubCategory_fk_id = ?", id, category, subcategory);
            }
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    /** Assigning an engineer also moves the work to "In Process" and records the promised completion date (the owner's request: no separate progress step). */
    private Object assign(Connection c, Principal p, int id, int engineerId, String expectedText) throws SQLException {
        if (id < 1 || engineerId < 1) throw fail(400, "A complaint and an engineer are required.");
        if (!canOperate(c, p, id, Principal.TASK_ASSIGN)) throw fail(403, "You are not authorized to assign this complaint.");
        if (count(c, "SELECT COUNT(*) FROM engineer WHERE engineer_pk_id = ? AND COALESCE(is_Deleted, 0) = 0", engineerId) != 1) throw fail(400, "Select an active engineer.");
        LocalDate expected = futureDate(expectedText);
        boolean column = hasExpected(c);
        c.setAutoCommit(false);
        try {
            StringBuilder sql = new StringBuilder("UPDATE complaint SET status = ?, engineer_fk_id = ?, complaint_status = ?"
                    + (column && expected != null ? ", expected_date = ?" : "") + (!column && expected != null ? ", comments = ?" : "")
                    + " WHERE complaint_pk_id = ? AND isDeleted = 0 AND status IN (?, ?)");
            List<Object> base = new ArrayList<>(Arrays.asList(ASSIGNED, String.valueOf(engineerId), String.valueOf(IN_PROCESS)));
            if (expected != null) base.add(column ? expected.format(ISO) : "Expected by " + expected.format(DMY_SLASH));
            base.addAll(Arrays.asList(id, PENDING, ASSIGNED));
            Object[] params = withScope(p, sql, base.toArray());
            if (update(c, sql.toString(), params) != 1) {
                throw fail(409, "Only pending or assigned complaints can be assigned to an engineer.");
            }
            update(c, "INSERT INTO engineer_history (complaint_id, engineer_id, assigned_date) VALUES (?,?,?)", id, String.valueOf(engineerId), today());
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
        Map<String, Object> eng = one(c, "SELECT engineer_name AS name, engineer_contact AS contact FROM engineer WHERE engineer_pk_id = ?", engineerId);
        mail(c, id, "engineer assigned", "An engineer has been assigned to your complaint CMP" + id + ": " + (eng == null ? "" : eng.get("name")
                + (eng.get("contact") == null ? "" : " (contact " + eng.get("contact") + ")")) + ".");
        return map("success", true, "status", "Assign Engineer");
    }

    // ------------------------------------------------------------------ CSV export / import (Super Admin)

    private static final List<String> EXPORT_HEADERS = Arrays.asList("complaint_no", "employee_code", "employee_name", "flat", "tower", "category", "subcategory", "description",
            "complaint_date", "priority", "status", "work_progress", "engineer", "expected_date", "solved_date", "tat_days", "comments");
    /** Only these columns of an uploaded file change a complaint; the others are for reading and are ignored. */
    private static final List<String> EDITABLE = Arrays.asList("engineer", "work_progress", "expected_date", "comments", "mark_solved");

    private String template() {
        List<String> head = new ArrayList<>(Arrays.asList("complaint_no"));
        head.addAll(EDITABLE);
        return UserAdminServlet.line(head) + UserAdminServlet.line(Arrays.asList("CMP123", "Engineer name", "Under Observation", "2026-12-01", "Short note", ""))
                + UserAdminServlet.line(Arrays.asList("# Delete this example row. Existing pending / assigned complaints only; nothing is created. A blank cell leaves that field unchanged. "
                    + "work_progress needs expected_date for Under Observation, Customer Not Available and Material Not Available. mark_solved = Yes completes the complaint.", "", "", "", "", ""));
    }

    private String export(Connection c, Principal p, HttpServletRequest request) throws SQLException {
        Filter f = filter(p, request);
        String from = FROM.replace(" WHERE a.isDeleted = 0", " LEFT JOIN common_constant ps ON ps.common_constant_id = NULLIF(a.complaint_status, '') AND ps.type = 'ComplaintStatus' WHERE a.isDeleted = 0");
        List<Map<String, Object>> rows = rows(c, "SELECT CONCAT('CMP', a.complaint_pk_id) AS complaint_no, a.emp_code AS employee_code, " + Scope.nameExpr("u") + " AS employee_name, f.flat_name AS flat, t.tower_name AS tower, "
                + "ac.asset_category_name AS category, sc.enggSubCategory_name AS subcategory, COALESCE(NULLIF(a.remark, ''), a.description, a.complaint_for) AS description, a.complaint_date AS complaint_date, "
                + "pr.common_constant_name AS priority, cc.common_constant_name AS status, ps.common_constant_name AS work_progress, e.engineer_name AS engineer, " + expectedSelect(c) + " AS expected_date, "
                + "a.complaint_solved_date AS solved_date, " + TAT + " AS tat_days, a.comments AS comments" + from + f.where + " ORDER BY a.complaint_pk_id LIMIT 20000", f.params);
        StringBuilder sb = new StringBuilder(UserAdminServlet.line(EXPORT_HEADERS));
        for (Map<String, Object> r : rows) {
            List<Object> cells = new ArrayList<>();
            for (String h : EXPORT_HEADERS) cells.add(r.get(h));
            sb.append(UserAdminServlet.line(cells));
        }
        return sb.toString();
    }

    private static final class Row {
        int line, id; String no, action, message, expected, comments; Integer engineerId, progressId; boolean solve;
        Map<String, Object> view() { return map("line", line, "complaintNo", no, "action", action, "message", message); }
    }

    private Object importCsv(Connection c, Principal p, HttpServletRequest request, boolean confirm) throws SQLException, IOException {
        List<List<String>> table = UserAdminServlet.readTable(request);
        List<String> head = new ArrayList<>();
        for (String h : table.get(0)) head.add(h.trim().toLowerCase(Locale.ROOT).replace(' ', '_'));
        if (!head.contains("complaint_no")) throw fail(400, "The first row must be the header row with a complaint_no column. Download the template.");
        for (String h : head) if (!h.isEmpty() && !EXPORT_HEADERS.contains(h) && !EDITABLE.contains(h)) throw fail(400, "Unknown column \"" + h + "\". Use the template columns.");
        if (table.size() - 1 > MAX_IMPORT_ROWS) throw fail(400, "At most " + MAX_IMPORT_ROWS + " rows per upload.");
        List<Row> out = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (int i = 1; i < table.size(); i++) {
            List<String> cells = table.get(i);
            Map<String, String> in = new LinkedHashMap<>();
            boolean blank = true;
            for (int k = 0; k < head.size(); k++) { String v = k < cells.size() ? cells.get(k).trim() : ""; if (!v.isEmpty()) blank = false; in.put(head.get(k), v); }
            if (blank || (!cells.isEmpty() && cells.get(0).trim().startsWith("#"))) continue;
            Row r = new Row();
            r.line = i + 1; r.no = in.get("complaint_no");
            try { plan(c, r, in); }
            catch (ApiException e) { r.action = "reject"; r.message = e.getMessage(); }
            if (r.id > 0 && !seen.add(r.id) && !"reject".equals(r.action)) { r.action = "reject"; r.message = r.no + " appears more than once in this file."; }
            out.add(r);
        }
        if (out.isEmpty()) throw fail(400, "The file has no data rows.");
        if (confirm) {
            for (Row r : out) {
                if (!"update".equals(r.action)) continue;
                try {
                    if (r.engineerId != null) assign(c, p, r.id, r.engineerId, "");
                    if (r.progressId != null) progress(c, p, r.id, r.progressId, r.solve ? null : r.comments, r.expected == null ? "" : r.expected);
                    if (r.solve) resolveStatus(c, p, r.id, r.comments);
                    r.action = "applied";
                } catch (ApiException e) { r.action = "failed"; r.message = e.getMessage(); }
            }
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String a : new String[]{"update", "unchanged", "reject"}) counts.put(a, 0);
        if (confirm) { counts.put("applied", 0); counts.put("failed", 0); }
        List<Map<String, Object>> view = new ArrayList<>();
        for (Row r : out) { counts.merge(r.action, 1, Integer::sum); view.add(r.view()); }
        if (confirm) counts.remove("update");
        return map("confirmed", confirm, "counts", counts, "total", out.size(), "rows", view);
    }

    /** Validates one import row against the stored complaint and fills {@code r} with what would change. */
    private void plan(Connection c, Row r, Map<String, String> in) throws SQLException {
        String digits = r.no.replaceAll("(?i)^CMP", "");
        if (!digits.matches("\\d{1,10}")) throw fail(400, "complaint_no must look like CMP123.");
        r.id = Integer.parseInt(digits);
        Map<String, Object> cur = one(c, "SELECT a.status AS status, e.engineer_name AS engName, a.complaint_status AS progressCode, ps.common_constant_name AS progress, a.comments AS comments, "
                + expectedSelect(c) + " AS expected FROM complaint a LEFT JOIN engineer e ON e.engineer_pk_id = a.engineer_fk_id "
                + "LEFT JOIN common_constant ps ON ps.common_constant_id = NULLIF(a.complaint_status, '') AND ps.type = 'ComplaintStatus' WHERE a.complaint_pk_id = ? AND a.isDeleted = 0", r.id);
        if (cur == null) throw fail(404, "Complaint " + r.no + " was not found (the import never creates complaints).");
        int status = ((Number) cur.get("status")).intValue();
        List<String> todo = new ArrayList<>();
        String eng = in.getOrDefault("engineer", ""), prog = in.getOrDefault("work_progress", ""), exp = in.getOrDefault("expected_date", ""), cm = in.getOrDefault("comments", "");
        r.solve = in.getOrDefault("mark_solved", "").matches("(?i)y|yes|true|1");
        if (eng.isEmpty() && prog.isEmpty() && exp.isEmpty() && cm.isEmpty() && !r.solve) { r.action = "unchanged"; r.message = "No change"; return; }
        if (status != PENDING && status != ASSIGNED) throw fail(409, "Only pending or assigned complaints can be changed.");
        if (cm.length() > 255) throw fail(400, "Comments must be 255 characters or fewer.");
        if (!eng.isEmpty() && !eng.equalsIgnoreCase(String.valueOf(cur.get("engName")))) {
            List<Map<String, Object>> m = rows(c, "SELECT engineer_pk_id AS id FROM engineer WHERE LOWER(TRIM(engineer_name)) = LOWER(?) AND COALESCE(is_Deleted, 0) = 0", eng);
            if (m.size() != 1) throw fail(400, m.isEmpty() ? "No active engineer is named \"" + eng + "\"." : "More than one active engineer is named \"" + eng + "\".");
            r.engineerId = ((Number) m.get(0).get("id")).intValue();
            todo.add("assign " + eng);
        }
        Integer progress = null;
        if (!prog.isEmpty()) {
            if (prog.equalsIgnoreCase("Completed")) throw fail(400, "Use mark_solved = Yes to complete a complaint.");
            Map<String, Object> m = one(c, "SELECT common_constant_id AS id FROM common_constant WHERE type = 'ComplaintStatus' AND LOWER(TRIM(common_constant_name)) = LOWER(?)", prog);
            if (m == null) throw fail(400, "Unknown work_progress \"" + prog + "\".");
            progress = ((Number) m.get("id")).intValue();
        } else if (!exp.isEmpty() || !cm.isEmpty()) {
            String code = cur.get("progressCode") == null ? "" : String.valueOf(cur.get("progressCode"));
            if (!code.matches("\\d+") || Integer.parseInt(code) == COMPLETED) throw fail(400, "Give work_progress together with expected_date or comments.");
            progress = Integer.parseInt(code);
        }
        if (progress != null) {
            LocalDate d = futureDate(exp);
            boolean needs = progress >= DATE_FROM && progress <= DATE_TO;
            if (needs && d == null) {
                if (cur.get("expected") == null || String.valueOf(cur.get("expected")).isEmpty()) throw fail(400, "expected_date is required for this work_progress.");
                d = LocalDate.parse(String.valueOf(cur.get("expected")), DMY_SLASH);   // keep the stored date
                if (d.isBefore(LocalDate.now())) throw fail(400, "The stored expected date has passed; give a new expected_date.");
            }
            boolean same = progress.toString().equals(String.valueOf(cur.get("progressCode"))) && (d == null || d.format(DMY_SLASH).equals(cur.get("expected"))) && (cm.isEmpty() || cm.equals(cur.get("comments")));
            if (!same) { r.progressId = progress; r.expected = d == null ? null : d.format(ISO); r.comments = cm.isEmpty() ? null : cm; todo.add("progress " + (prog.isEmpty() ? "details" : prog) + (d == null ? "" : " by " + d.format(DMY_SLASH))); }
        }
        if (r.solve) { r.comments = cm.isEmpty() ? null : cm; todo.add("mark solved"); }
        if (todo.isEmpty()) { r.action = "unchanged"; r.message = "No change"; return; }
        r.action = "update"; r.message = "Will: " + String.join(", ", todo);
    }

    /** E-mails the complaint's employee; never throws. */
    private static void mail(Connection c, int id, String subject, String message) {
        try {
            Map<String, Object> r = one(c, "SELECT emp_code AS emp FROM complaint WHERE complaint_pk_id = ?", id);
            if (r != null && r.get("emp") != null) Notifier.notify(c, (String) r.get("emp"), false, "CMP" + id, "CMP" + id + ": " + subject, message);
        } catch (SQLException e) { /* mail is best effort */ }
    }

    private Object progress(Connection c, Principal p, int id, int progressStatus, String comments, String expectedText) throws SQLException {
        if (!canOperate(c, p, id, Principal.TASK_CHANGE_STATUS)) throw fail(403, "You are not authorized to update this complaint.");
        if (progressStatus == COMPLETED || count(c, "SELECT COUNT(*) FROM common_constant WHERE common_constant_id = ? AND type = 'ComplaintStatus'", progressStatus) != 1) {
            throw fail(400, "Select a valid work-progress status (use Resolve to complete a complaint).");
        }
        LocalDate expected = null;
        if (progressStatus >= DATE_FROM && progressStatus <= DATE_TO) {
            expected = futureDate(expectedText);
            if (expected == null) throw fail(400, "Expected completion date is required for this status.");
        }
        boolean column = hasExpected(c);
        String shown = expected == null ? null : expected.format(DMY_SLASH);
        // Without the expected_date column the promise is kept in the comment text, so nothing is lost before the ALTER is run.
        if (!column && shown != null) { String t = "Expected by " + shown + (comments == null ? "" : ". " + comments); comments = t.substring(0, Math.min(255, t.length())); }
        StringBuilder sql = new StringBuilder("UPDATE complaint SET complaint_status = ?, comments = COALESCE(?, comments)" + (column ? ", expected_date = ?" : "")
                + " WHERE complaint_pk_id = ? AND isDeleted = 0 AND status IN (?, ?)");
        List<Object> base = new ArrayList<>(Arrays.asList(String.valueOf(progressStatus), comments));
        if (column) base.add(expected == null ? null : expected.format(ISO));
        base.addAll(Arrays.asList(id, PENDING, ASSIGNED));
        Object[] params = withScope(p, sql, base.toArray());
        if (update(c, sql.toString(), params) != 1) {
            throw fail(409, "Only open complaints can be updated.");
        }
        Map<String, Object> name = one(c, "SELECT common_constant_name AS name FROM common_constant WHERE common_constant_id = ?", progressStatus);
        mail(c, id, "work update: " + name.get("name"), "Work on your complaint CMP" + id + " is now: " + name.get("name") + "."
                + (shown == null ? "" : "\nExpected completion date: " + shown + ".") + (comments == null ? "" : "\nComments: " + comments));
        return map("success", true);
    }

    /** Reject: the complaint is closed as "Rejected" (28); a reason is required and the date is kept in the solved-date column. */
    private Object reject(Connection c, Principal p, int id, String reason) throws SQLException {
        if (!canOperate(c, p, id, Principal.TASK_CLOSE)) throw fail(403, "You are not authorized to reject this complaint.");
        StringBuilder sql = new StringBuilder("UPDATE complaint SET status = ?, complaint_solved_date = ?, complaint_closed_by = ?, comments = ? WHERE complaint_pk_id = ? AND isDeleted = 0 AND status IN (?, ?)");
        Object[] params = withScope(p, sql, REJECTED, today(), p.userId() > 0 ? p.userId() : null, reason, id, PENDING, ASSIGNED);
        if (update(c, sql.toString(), params) != 1) throw fail(409, "Only pending or assigned complaints can be rejected.");
        mail(c, id, "rejected", "Your complaint CMP" + id + " was rejected on " + today() + ".\nReason: " + reason);
        return map("success", true, "status", "Rejected");
    }

    // ------------------------------------------------------------------ attachments and completion report

    private static final long MAX_FILE = 5L * 1024 * 1024;

    private static String fileExt(byte[] b) {
        if (b.length > 4 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F') return "pdf";
        if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return "jpg";
        if (b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "png";
        return null;
    }

    /** Files already written for this request, so they can be removed if the database step fails. */
    private final class Stored {
        final java.nio.file.Path root; final List<String[]> saved = new ArrayList<>();   // {relative path, display name}
        Stored() {
            String base = databaseConfig.property("documents.basePath");
            if (base == null) throw fail(503, "File storage is not configured on this server (documents.basePath), so nothing could be attached. Nothing was changed.");
            root = java.nio.file.Paths.get(base).toAbsolutePath().normalize();
        }
        void add(int id, byte[] data, String ext, String display) {
            String rel = new java.text.SimpleDateFormat("yyyyMM").format(new java.util.Date()) + "/cmp" + id + "-" + System.currentTimeMillis() + "-" + (saved.size() + 1) + "." + ext;
            java.nio.file.Path t = root.resolve(rel).normalize();
            if (!t.startsWith(root)) throw fail(400, "Invalid file path.");
            try { java.nio.file.Files.createDirectories(t.getParent()); java.nio.file.Files.write(t, data); }
            catch (IOException e) { discard(); throw fail(503, "The file could not be stored on the server."); }
            saved.add(new String[]{rel, display});
        }
        void discard() { for (String[] s : saved) try { java.nio.file.Files.deleteIfExists(root.resolve(s[0])); } catch (IOException ignored) { /* nothing more to clean */ } saved.clear(); }
        void record(Connection c, int id) throws SQLException {
            for (String[] s : saved) update(c, "INSERT INTO complaint_documents (complaint_fk_id, doc_name, doc_path) VALUES (?,?,?)", id, s[1], s[0]);
        }
    }

    /** Reads the uploaded "files" parts (PDF, JPG or PNG up to 5 MB each) into the store. */
    private void readFiles(HttpServletRequest request, int id, Stored st) throws IOException {
        if (request.getContentType() == null || !request.getContentType().toLowerCase().startsWith("multipart/")) return;
        try {
            for (javax.servlet.http.Part part : request.getParts()) {
                if (!"files".equals(part.getName()) || part.getSubmittedFileName() == null || part.getSubmittedFileName().isEmpty()) continue;
                if (part.getSize() > MAX_FILE) { st.discard(); throw fail(400, "Each file must be 5 MB or smaller."); }
                byte[] data;
                try (java.io.InputStream in = part.getInputStream()) { data = in.readNBytes((int) MAX_FILE + 1); }
                String ext = fileExt(data);
                if (ext == null) { st.discard(); throw fail(400, "Only PDF, JPG or PNG files can be attached."); }
                st.add(id, data, ext, part.getSubmittedFileName().replaceAll("[^A-Za-z0-9._ -]", "_"));
            }
        } catch (IllegalStateException e) {
            st.discard(); throw fail(400, "Each file must be 5 MB or smaller (12 MB in total).");
        } catch (javax.servlet.ServletException e) {
            st.discard(); throw fail(400, "The files could not be read.");
        }
    }

    /** POST action=attach: adds PDF / JPG / PNG files (signed job card, material list) to an open complaint. */
    private Object attach(Connection c, Principal p, HttpServletRequest request, int id) throws SQLException, IOException {
        if (!canOperate(c, p, id, Principal.TASK_CLOSE) && !canOperate(c, p, id, Principal.TASK_ASSIGN)) throw fail(403, "You are not authorized to attach files to this complaint.");
        Stored st = new Stored();
        readFiles(request, id, st);
        if (st.saved.isEmpty()) throw fail(400, "Choose at least one PDF, JPG or PNG file.");
        try { st.record(c, id); } catch (SQLException | RuntimeException e) { st.discard(); throw e; }
        return map("success", true, "count", st.saved.size());
    }

    /** Asset rows sent as repeated assetName / assetQty / assetAmount fields; blank rows are skipped. */
    private static List<Object[]> readAssets(HttpServletRequest request) {
        String[] n = request.getParameterValues("assetName"), q = request.getParameterValues("assetQty"), a = request.getParameterValues("assetAmount");
        List<Object[]> out = new ArrayList<>();
        if (n == null) return out;
        for (int i = 0; i < n.length; i++) {
            String name = n[i] == null ? "" : n[i].trim();
            String qty = q == null || i >= q.length ? "" : q[i].trim(), amt = a == null || i >= a.length ? "" : a[i].trim();
            if (name.isEmpty() && qty.isEmpty() && amt.isEmpty()) continue;
            if (name.isEmpty() || name.length() > 100) throw fail(400, "Row " + (i + 1) + ": asset name is required (up to 100 characters).");
            if (!qty.matches("\\d{1,4}") || Integer.parseInt(qty) < 1) throw fail(400, "Row " + (i + 1) + ": quantity must be a whole number of 1 or more.");
            if (!amt.matches("\\d{1,7}(\\.\\d{1,2})?")) throw fail(400, "Row " + (i + 1) + ": amount must be a number such as 250 or 250.50.");
            out.add(new Object[]{name, Integer.parseInt(qty), new java.math.BigDecimal(amt)});
        }
        return out;
    }

    private static byte[] report(Map<String, Object> d, List<Object[]> assets, String comments) {
        SimplePdf pdf = new SimplePdf();
        pdf.fill(SimplePdf.left(), pdf.y(), SimplePdf.right() - SimplePdf.left(), 34, 0.25, 0.35, 0.5);
        pdf.gap(22); pdf.text(SimplePdf.left() + 12, "Complaint completion report - " + d.get("requestCode"), 15, true, 1, 1, 1); pdf.gap(24);
        String[][] info = {{"Category", String.valueOf(d.get("category") == null ? "-" : d.get("category")) + (d.get("subcategory") == null ? "" : " / " + d.get("subcategory"))},
                {"Employee", d.get("employeeName") + " (" + d.get("employeeCode") + ")"}, {"Quarter", d.get("accommodation") + " " + d.get("tower") + " " + d.get("floor") + " " + d.get("flat")},
                {"Raised on", String.valueOf(d.get("requestDate"))}, {"Engineer", String.valueOf(d.get("engineer") == null ? "-" : d.get("engineer"))},
                {"Completed on", today()}, {"Complaint", String.valueOf(d.get("description") == null ? "-" : d.get("description"))}};
        for (String[] r : info) {
            String v = r[1].replace("null", "-").replaceAll("\\s+", " ").trim();
            pdf.line(SimplePdf.left(), r[0] + ":  " + (v.length() > 95 ? v.substring(0, 95) + "..." : v), 10, false);
        }
        if (comments != null) pdf.line(SimplePdf.left(), "Remarks:  " + comments, 10, false);
        pdf.gap(10);
        double[] xs = {SimplePdf.left() + 4, SimplePdf.left() + 40, 330, 400, SimplePdf.right()};
        pdf.line(SimplePdf.left(), "Assets changed / repaired", 12, true);
        pdf.row(xs, new String[]{"#", "Asset name", "Qty", "Amount", "Total"}, 10, true, new boolean[]{false, false, true, true, true});
        java.math.BigDecimal grand = java.math.BigDecimal.ZERO;
        int i = 1;
        for (Object[] a : assets) {
            java.math.BigDecimal total = ((java.math.BigDecimal) a[2]).multiply(java.math.BigDecimal.valueOf((Integer) a[1]));
            grand = grand.add(total);
            String nm = (String) a[0];
            pdf.row(xs, new String[]{String.valueOf(i++), nm.length() > 48 ? nm.substring(0, 48) : nm, String.valueOf(a[1]), ((java.math.BigDecimal) a[2]).toPlainString(), total.toPlainString()}, 10, false, new boolean[]{false, false, true, true, true});
        }
        if (assets.isEmpty()) pdf.line(SimplePdf.left() + 4, "No assets were changed or repaired.", 10, false);
        pdf.gap(6);
        pdf.line(SimplePdf.left() + 4, "Total amount:  " + grand.toPlainString(), 12, true);
        pdf.gap(34);
        pdf.rule(SimplePdf.left(), SimplePdf.left() + 180, pdf.y()); pdf.rule(SimplePdf.right() - 180, SimplePdf.right(), pdf.y());
        pdf.gap(4); pdf.text(SimplePdf.left(), "Sign of technician", 9, false, 0.3, 0.3, 0.3); pdf.text(SimplePdf.right() - 180, "Sign of requisitioner", 9, false, 0.3, 0.3, 0.3);
        return pdf.toBytes();
    }

    private Object resolve(Connection c, Principal p, int id, String comments, HttpServletRequest request) throws SQLException, IOException {
        if (!canOperate(c, p, id, Principal.TASK_CLOSE)) throw fail(403, "You are not authorized to close this complaint.");
        List<Object[]> assets = readAssets(request);
        boolean multipart = request.getContentType() != null && request.getContentType().toLowerCase().startsWith("multipart/");
        Stored st = null;
        if (multipart || !assets.isEmpty()) {
            st = new Stored();
            readFiles(request, id, st);
            if (!assets.isEmpty() || !st.saved.isEmpty()) {
                @SuppressWarnings("unchecked") Map<String, Object> d = (Map<String, Object>) detail(c, p, id);
                st.add(id, report(d, assets, comments), "pdf", "CMP" + id + "-completion-report.pdf");
            }
        }
        try {
            Object result = resolveStatus(c, p, id, comments);
            if (st != null) st.record(c, id);
            return result;
        } catch (SQLException | RuntimeException e) {
            if (st != null) st.discard();
            throw e;
        }
    }

    private Object resolveStatus(Connection c, Principal p, int id, String comments) throws SQLException {
        StringBuilder sql = new StringBuilder("UPDATE complaint SET status = ?, complaint_status = ?, complaint_solved_date = ?, complaint_closed_by = ?, comments = COALESCE(?, comments) "
                + "WHERE complaint_pk_id = ? AND isDeleted = 0 AND status IN (?, ?)");
        Object[] params = withScope(p, sql, SOLVED, String.valueOf(COMPLETED), today(), p.userId() > 0 ? p.userId() : null, comments, id, PENDING, ASSIGNED);
        if (update(c, sql.toString(), params) != 1) {
            throw fail(409, "Only pending or assigned complaints can be resolved.");
        }
        mail(c, id, "completed", "Your complaint CMP" + id + " has been completed (Solved) on " + today() + "." + (comments == null ? "" : "\nComments: " + comments));
        return map("success", true, "status", "Solved");
    }
}
