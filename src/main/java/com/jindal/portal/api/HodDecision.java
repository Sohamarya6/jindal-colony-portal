package com.jindal.portal.api;

import com.jindal.portal.security.Principal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Decision made from the HOD "New requests" cards: Approve = "Approved By HOD" (2), Reject = "Rejected By HOD" (4).
 * The codes and the role rule come from {@link RequestReview} (nothing is redefined here); this class adds only what a card needs:
 * the request must still be Pending By HOD (1) and one atomic {@code UPDATE ... WHERE status = 1} writes the decision.
 *
 * <p>Answers: 400 bad input, 403 role / not the employee's HOD / own request, 404 unknown request, 409 already decided.
 * When the optional decision-log columns exist ({@link DecisionLog}) the same UPDATE also stores who decided, when and the
 * rejection reason (required then). When they do not exist the decision is saved without them and nothing fails.
 */
public final class HodDecision {
    private HodDecision() { }

    public static Map<String, Object> decide(Connection c, Principal p, int id, boolean approve, String reason) throws SQLException {
        RequestReview.Action a = approve ? RequestReview.Action.REVISED_APPROVAL_BY_HOD : RequestReview.Action.REVISED_REJECTION_BY_HOD;
        if (id < 1) throw ApiServlet.fail(400, "A valid request ID is required.");
        if (!RequestReview.roleAllows(p, a)) throw ApiServlet.fail(403, "HOD Approver or Super Admin access is required for this action.");
        boolean log = DecisionLog.ready(c);
        String why = reason == null ? "" : reason.trim();
        if (!approve && log && why.isEmpty()) throw ApiServlet.fail(400, "A reason is required to reject a request.");
        if (why.length() > 255) throw ApiServlet.fail(400, "The reason must be 255 characters or fewer.");

        RequestReview.Table t = RequestReview.ACCOMMODATION;
        Map<String, Object> row = ApiServlet.one(c, "SELECT a.status AS status, a.emp_code AS employeeCode FROM accom_request a WHERE a.accom_req_pk_id = ? AND a.isDeleted = 0", id);
        if (row == null) throw ApiServlet.fail(404, "Request was not found.");
        if (!p.isAdmin()) {
            Scope team = Scope.resolve(p, "team", "a", "hod_name", false);
            List<Object> params = new ArrayList<>();
            params.add(id);
            params.addAll(team.params);
            if (ApiServlet.count(c, "SELECT COUNT(*) FROM accom_request a WHERE a.accom_req_pk_id = ? AND a.isDeleted = 0" + team.sql, params) != 1) {
                throw ApiServlet.fail(403, "This request is outside your HOD team.");
            }
        }
        if (row.get("employeeCode") != null && String.valueOf(row.get("employeeCode")).equalsIgnoreCase(p.employeeCode())) {
            throw ApiServlet.fail(403, "You cannot review your own request.");
        }
        int changed;
        if (log) {
            String decider = p.hodKey() != null ? p.hodKey() : p.employeeCode();
            changed = ApiServlet.update(c, "UPDATE accom_request SET status = ?, hod_decided_by = ?, hod_decided_date = NOW(), hod_decision_reason = ? "
                    + "WHERE accom_req_pk_id = ? AND isDeleted = 0 AND status = ?", a.status, decider, approve ? null : why, id, RequestReview.PENDING_BY_HOD);
        } else {
            changed = ApiServlet.update(c, "UPDATE accom_request SET status = ? WHERE accom_req_pk_id = ? AND isDeleted = 0 AND status = ?", a.status, id, RequestReview.PENDING_BY_HOD);
        }
        if (changed != 1) throw ApiServlet.fail(409, t.code + id + " has already been decided. Reload the list.");
        Map<String, Object> label = ApiServlet.one(c, "SELECT common_constant_name AS name FROM common_constant WHERE common_constant_id = ?", a.status);
        Notifier.notify(c, (String) row.get("employeeCode"), false, t.code + id, t.code + id + ": " + a.label,
                "Your accommodation request " + t.code + id + " has been updated: " + a.label + "." + (approve || why.isEmpty() ? "" : "\nReason: " + why));
        return ApiServlet.map("success", true, "id", id, "requestCode", t.code + id, "action", a.label, "statusCode", a.status, "status", label == null ? null : label.get("name"), "logged", log);
    }
}
