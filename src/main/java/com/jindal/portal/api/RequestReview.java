package com.jindal.portal.api;

import com.jindal.portal.security.Principal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The four review actions of the original "Approved/Pending Request" screens, shared by accommodation and
 * shifting requests.
 *
 * <p>Source (cmp-Angul-New): {@code admin-dashboard.jsp} lines 185-190 / 819 / 849 and {@code approver-dashboard.jsp}
 * lines 108-115 / 1200-1205 / 1240-1244 render an Action {@code <select>} whose option values are written verbatim by
 * {@code PUT /app/update-request/{reqId}/{status}} ({@code AccomRequestController.updateRequest} &rarr;
 * {@code UPDATE AccomRequest SET status = :status}) and {@code /app/update-shift-request/{reqId}/{status}}
 * (&rarr; {@code shift_request.status}):
 * <ul>
 *   <li>2 "Revised Approval By HOD", 4 "Revised Rejection By HOD": offered on the HOD screen (approver-dashboard,
 *       rows where {@code hodName == HOD user.username}) and on the Super Admin screen;</li>
 *   <li>5 "Approved By HAC", 6 "Rejected By HAC": offered only on the Super Admin screen (admin-dashboard;
 *       HomeController routes ROLE_SUPERADMIN there and ROLE_HOD_APPROVER to approver-dashboard).</li>
 * </ul>
 * Both screens show the dropdown only on rows with status 1 or 2, never on the signed-in user's own request
 * ({@code empCode != user.empCode}). The original endpoint itself checked nothing; here every rule is enforced on
 * the server and each change is one {@code UPDATE ... WHERE status = <current>} (409 when it no longer matches).
 * All four codes already exist in {@code common_constant}; status labels are read from that table.
 */
public final class RequestReview {
    public static final int PENDING_BY_HOD = 1, APPROVED_BY_HOD = 2, REJECTED_BY_HOD = 4, FINAL_APPROVED = 5, REJECT_BY_ADMIN = 6;

    public enum Action {
        REVISED_APPROVAL_BY_HOD(APPROVED_BY_HOD, "Revised Approval By HOD", true, PENDING_BY_HOD),
        REVISED_REJECTION_BY_HOD(REJECTED_BY_HOD, "Revised Rejection By HOD", true, PENDING_BY_HOD, APPROVED_BY_HOD),
        APPROVED_BY_HAC(FINAL_APPROVED, "Approved By HAC", false, PENDING_BY_HOD, APPROVED_BY_HOD),
        REJECTED_BY_HAC(REJECT_BY_ADMIN, "Rejected By HAC", false, PENDING_BY_HOD, APPROVED_BY_HOD);

        public final int status;
        public final String label;
        /** true: HOD action (team HOD or Super Admin); false: HAC action (Super Admin only). */
        public final boolean hodAction;
        private final List<Integer> from;

        Action(int status, String label, boolean hodAction, Integer... from) {
            this.status = status; this.label = label; this.hodAction = hodAction; this.from = Arrays.asList(from);
        }

        /**
         * Allowed source statuses. The original screens list rows with status 1 or 2; setting 2 on a request that is
         * already 2 would change nothing, so Revised Approval is offered from 1 only.
         */
        public boolean allowedFrom(int current) { return from.contains(current); }

        public static Action forStatus(int status) {
            for (Action a : values()) if (a.status == status) return a;
            return null;
        }
    }

    /** Request table description. */
    public static final class Table {
        final String name, pk, code;
        public Table(String name, String pk, String code) { this.name = name; this.pk = pk; this.code = code; }
    }
    public static final Table ACCOMMODATION = new Table("accom_request", "accom_req_pk_id", "REQ");
    public static final Table SHIFT = new Table("shift_request", "shift_req_pk_id", "SFTREQ");

    private RequestReview() { }

    /** Whether the principal holds the role for this action at all (before scope and status). */
    public static boolean roleAllows(Principal p, Action a) {
        return p.isAdmin() || (a.hodAction && p.isHod());
    }

    /**
     * Actions the principal may take on a row. {@code inTeam} must be true only when the request is in the
     * principal's HOD team scope.
     */
    public static List<Map<String, Object>> actions(Principal p, int status, String employeeCode, boolean inTeam) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (employeeCode != null && employeeCode.equalsIgnoreCase(p.employeeCode())) return out;
        for (Action a : Action.values()) {
            if (!a.allowedFrom(status)) continue;
            boolean ok = p.isAdmin() || (a.hodAction && p.isHod() && inTeam);
            if (ok) out.add(ApiServlet.map("status", a.status, "label", a.label, "hac", !a.hodAction));
        }
        return out;
    }

    /** Applies one review action. 400 unknown action, 403 role/own request, 404 outside scope, 409 wrong state. */
    public static Map<String, Object> apply(Connection c, Principal p, Table t, int id, int target) throws SQLException {
        Action a = Action.forStatus(target);
        if (a == null) throw ApiServlet.fail(400, "Unknown review action.");
        if (id < 1) throw ApiServlet.fail(400, "A valid request ID is required.");
        if (!roleAllows(p, a)) {
            throw ApiServlet.fail(403, a.hodAction ? "HOD Approver or Super Admin access is required for this action."
                    : "Only the Super Admin (House Allotment Committee) can take this action.");
        }
        Map<String, Object> row = ApiServlet.one(c, "SELECT a.status AS status, a.emp_code AS employeeCode FROM " + t.name + " a WHERE a." + t.pk + " = ? AND a.isDeleted = 0", id);
        if (row == null) throw ApiServlet.fail(404, "Request was not found.");
        if (!p.isAdmin()) {
            // Scope check: a HOD may act only on the team's requests (403 when the request exists but belongs to another team).
            Scope team = Scope.resolve(p, "team", "a", "hod_name", false);
            List<Object> params = new ArrayList<>();
            params.add(id);
            params.addAll(team.params);
            if (ApiServlet.count(c, "SELECT COUNT(*) FROM " + t.name + " a WHERE a." + t.pk + " = ? AND a.isDeleted = 0" + team.sql, params) != 1) {
                throw ApiServlet.fail(403, "This request is outside your HOD team.");
            }
        }
        if (row.get("employeeCode") != null && String.valueOf(row.get("employeeCode")).equalsIgnoreCase(p.employeeCode())) {
            throw ApiServlet.fail(403, "You cannot review your own request.");
        }
        int current = row.get("status") == null ? 0 : ((Number) row.get("status")).intValue();
        if (!a.allowedFrom(current)) {
            throw ApiServlet.fail(409, "\"" + a.label + "\" is not possible: " + t.code + id + " is no longer in a state that allows it.");
        }
        // Single atomic transition guarded by the state that was checked.
        if (ApiServlet.update(c, "UPDATE " + t.name + " SET status = ? WHERE " + t.pk + " = ? AND isDeleted = 0 AND status = ?", a.status, id, current) != 1) {
            throw ApiServlet.fail(409, t.code + id + " was changed by someone else. Reload and try again.");
        }
        Map<String, Object> label = ApiServlet.one(c, "SELECT common_constant_name AS name FROM common_constant WHERE common_constant_id = ?", a.status);
        Notifier.notify(c, (String) row.get("employeeCode"), false, t.code + id, t.code + id + ": " + a.label,
                "Your " + (t == SHIFT ? "shifting" : "accommodation") + " request " + t.code + id + " has been updated: " + a.label + ".");
        return ApiServlet.map("success", true, "id", id, "requestCode", t.code + id, "action", a.label,
                "statusCode", a.status, "status", a.status == REJECT_BY_ADMIN ? "Rejected By HAC" : label == null ? null : label.get("name"));
    }
}
