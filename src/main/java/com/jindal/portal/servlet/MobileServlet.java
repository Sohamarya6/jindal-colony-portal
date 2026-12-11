package com.jindal.portal.servlet;

import com.jindal.portal.api.Json;
import com.jindal.portal.api.Notifier;
import com.jindal.portal.api.UserOps;
import com.jindal.portal.security.DatabaseConfig;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.servlet.ServletException;
import javax.servlet.annotation.MultipartConfig;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.Part;
import org.mindrot.jbcrypt.BCrypt;

/**
 * The mobile app API of the original colony portal ({@code /service/...}), ported to the new portal with the original
 * request and response shapes (the same property names the old Hibernate entities produced), so the existing app can keep calling it.
 *
 * <p>Like the original, these calls carry NO session or token: the caller names the employee (empCode, mobile, hodName ...).
 * Anyone who can reach the server can therefore read or change what these calls allow. Switch the whole API off with the
 * Java option {@code -Djindal.mobile.api=false}.
 *
 * <p>Differences from the original, all for safety: every query is parameterised; passwords are BCrypt-checked and never returned;
 * a new sign-up gets a random temporary password (not "12345"); password-reset does not echo the password; OTP login needs an SMS gateway
 * (the OTP is sent by SMS only, not echoed in the response as the original did; needs conf/portal-sms.properties).
 */
@WebServlet(name = "MobileServlet", urlPatterns = "/service/*")
@MultipartConfig(maxFileSize = 6 * 1024 * 1024, maxRequestSize = 8 * 1024 * 1024)
public class MobileServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    private transient DatabaseConfig db;
    private transient Entities ents;

    @Override
    public void init() throws ServletException {
        db = DatabaseConfig.load(getClass().getClassLoader());
        ents = new Entities();
    }

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setContentType("application/json;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        if ("false".equalsIgnoreCase(System.getProperty("jindal.mobile.api", "true"))) { response.setStatus(404); response.getWriter().write("{\"success\":false,\"message\":\"The mobile API is switched off.\"}"); return; }
        String path = request.getPathInfo() == null ? "" : request.getPathInfo().replaceAll("/+$", "").replaceAll("\\.jisl$", "");
        Map<String, Object> out = new LinkedHashMap<>();
        try (Connection c = db.openConnection()) {
            Ctx x = new Ctx(c, request);
            if (!handle(path, x, out)) { response.setStatus(404); out.clear(); out.put("success", false); out.put("message", "Unknown service " + path); }
        } catch (BadInput e) {
            out.clear(); out.put("success", false); out.put("message", e.getMessage());
        } catch (SQLException | RuntimeException e) {
            getServletContext().log("MobileServlet " + path, e);
            out.clear(); out.put("success", false); out.put("message", "Some error occur.");
        }
        response.getWriter().write(Json.write(out));
    }

    private static final class BadInput extends RuntimeException {
        private static final long serialVersionUID = 1L;
        BadInput(String m) { super(m); }
    }

    /** One call: connection, request parameters and the optional JSON body. */
    private final class Ctx {
        final Connection c; final HttpServletRequest r; private Map<String, Object> body;
        Ctx(Connection c, HttpServletRequest r) { this.c = c; this.r = r; }
        String p(String name) { String v = r.getParameter(name); return v == null ? "" : v.trim(); }
        Map<String, Object> body() throws IOException {
            if (body == null) {
                String ct = r.getContentType() == null ? "" : r.getContentType().toLowerCase(Locale.ROOT);
                String text = ct.startsWith("application/json") || ct.startsWith("text/") || ct.isEmpty() ? new String(r.getInputStream().readNBytes(1_000_000), StandardCharsets.UTF_8) : "";
                body = text.isBlank() ? new HashMap<>() : MiniJson.object(text);
            }
            return body;
        }
    }

    // ------------------------------------------------------------------ dispatch

    private boolean handle(String path, Ctx x, Map<String, Object> out) throws SQLException, IOException {
        Connection c = x.c;
        switch (path) {
            // ---- lists used by the sign-up and request forms
            case "/getDepartment": ok(out); out.put("departmentList", ents.list(c, "Department", "COALESCE(is_deleted,0)=0")); return true;
            case "/getDesignation": ok(out); out.put("designationList", ents.list(c, "Designation", "COALESCE(is_deleted,0)=0")); return true;
            case "/getCompany": ok(out); out.put("companyList", ents.list(c, "Company", "COALESCE(is_Deleted,0)=0")); return true;
            case "/getLocation": ok(out); out.put("locationList", ents.list(c, "Location", "COALESCE(is_Deleted,0)=0")); return true;
            case "/getQuaterType": ok(out); out.put("quaterList", ents.list(c, "QuaterDesginationMapping", "COALESCE(is_deleted,0)=0 AND designation LIKE ?", "%," + x.p("designation") + ",%")); return true;
            case "/getCategory": ok(out); out.put("catList", ents.list(c, "AssetCategory", "COALESCE(is_deleted,0)=0")); return true;
            case "/getSubCategory": ok(out); out.put("subCatList", ents.list(c, "EnggSubCategory", "COALESCE(is_Deleted,0)=0 AND assetCategory_fk_id=?", x.p("assetCategoryPkId"))); return true;
            case "/getPriority": {
                Map<String, Object> sub = ents.first(c, "EnggSubCategory", "COALESCE(is_Deleted,0)=0 AND enggSubCategory_pk_id=?", x.p("assetSubCategoryPkId"));
                if (sub == null) return fail(out, "Priority List  not Found");
                ok(out); out.put("priority", ents.first(c, "CommonConstant", "common_constant_id=?", String.valueOf(sub.get("priority")))); return true;
            }
            case "/getSlg": {
                Map<String, Object> sub = ents.first(c, "EnggSubCategory", "COALESCE(is_Deleted,0)=0 AND enggSubCategory_pk_id=?", x.p("enggSubCategoryPkId"));
                if (sub == null) return fail(out, "Slg are not Found");
                ok(out); out.put("subCatList", sub); return true;
            }
            case "/getDomainList": ok(out); out.put("domainList", ents.list(c, "Domain", "1=1")); return true;
            case "/getDomain": { Map<String, Object> d = ents.first(c, "Domain", "domain_pk_id=?", x.p("domainPkId")); if (d == null) return fail(out, "Domain not Found"); ok(out); out.put("domain", d); return true; }
            case "/getHodDetails": ok(out); out.put("hodList", ents.list(c, "User", "user_pk_id IN (SELECT MIN(user_pk_id) FROM user WHERE COALESCE(is_deleted,0)=0 AND location_fk_id=? AND department_fk_id=? GROUP BY hod_emailId)", x.p("location"), x.p("department"))); return true;

            // ---- sign-in and account
            case "/loginUser": return login(x, out);
            case "/verifyUser": return verifyOtp(x, out);
            case "/deleteUser": return deleteUser(x, out);
            case "/checkCleanlinessStatusOfMyHouseGlobal": return cleanGlobal(x, out);
            case "/ssoUser": {
                Map<String, Object> u = ents.first(c, "User", "COALESCE(is_deleted,0)=0 AND user_id=?", x.p("email"));
                if (u == null) return fail(out, "userDetails  not Found");
                ok(out); out.put("user", u); return true;
            }
            case "/userDetails": return userDetails(x, out);
            case "/signUp": return signUp(x, out);
            case "/changePassword": return changePassword(x, out);
            case "/resetPassword": return resetPassword(x, out);

            // ---- accommodation and shifting requests
            case "/applyforaccomodation": return applyAccom(x, out);
            case "/detailsofaccomodation": ok(out); out.put("detailsAccomList", ents.list(c, "AccomRequest", "COALESCE(isDeleted,0)=0 AND emp_code=?", x.p("empCode"))); return true;
            case "/applyforshiftaccomodation": return applyShift(x, out);
            case "/detailsofshiftaccomodation": ok(out); out.put("detailsAccomShiftList", ents.list(c, "ShiftRequest", "COALESCE(isDeleted,0)=0 AND emp_code=?", x.p("empCode"))); return true;
            case "/rejectaccomodation": {
                ok(out);
                if (!x.p("empCode").isEmpty()) out.put("accomList", ents.list(c, "AccomRequest", "COALESCE(isDeleted,0)=0 AND emp_code=?", x.p("empCode")));
                else out.put("accomList", ents.list(c, "AccomRequest", "COALESCE(isDeleted,0)=0 AND STR_TO_DATE(req_date,'%d/%m/%Y') BETWEEN STR_TO_DATE(?,'%d/%m/%Y') AND STR_TO_DATE(?,'%d/%m/%Y')", x.p("startDate"), x.p("endDate")));
                return true;
            }

            // ---- complaints
            case "/registerComplaint": return registerComplaint(x, out);
            case "/getcomplaintdetails": {
                Map<String, Object> cp = ents.first(c, "Complaint", "COALESCE(isDeleted,0)=0 AND complaint_pk_id=?", x.p("complaintPkId"));
                if (cp == null) return fail(out, "Complaint Details  not Found");
                ok(out); out.put("priorityLevel", ents.first(c, "CommonConstant", "common_constant_id=?", String.valueOf(cp.get("priorityLevel"))));
                out.put("complaintStatus", ents.first(c, "CommonConstant", "common_constant_id=?", String.valueOf(cp.get("complaintStatus"))));
                out.put("complaint", cp); out.put("refNo", "TMP/" + cp.get("complaintPkId")); return true;
            }
            case "/getcomplaintlist": ok(out); out.put("compList", ents.list(c, "Complaint", "emp_code=?", x.p("empCode"))); return true;
            case "/documentUpload": return documentUpload(x, out);
            case "/feedback": return feedback(x, out);
            case "/getFeedback": ok(out); out.put("feedback", ents.first(c, "Feedback", "complaint_fk_id=?", x.p("complaintFkId"))); return true;

            // ---- HOD
            case "/getaccomodationlist": ok(out); out.put("accommodation", ents.list(c, "AccomRequest", "hod_name=? AND COALESCE(isDeleted,0)=0", x.p("hodName"))); return true;
            case "/getaccomodationshiftlist": ok(out); out.put("accommodationshift", ents.list(c, "ShiftRequest", "hod_name=?", x.p("hodName"))); return true;
            case "/getaccomodationlistdetails": { Map<String, Object> a = ents.first(c, "AccomRequest", "COALESCE(isDeleted,0)=0 AND accom_req_pk_id=?", x.p("accomReqPkId")); if (a == null) return fail(out, "Accomdation Details are not Found"); ok(out); out.put("accomRequest", a); return true; }
            case "/getaccomodationlistshiftdetails": { Map<String, Object> a = ents.first(c, "ShiftRequest", "COALESCE(isDeleted,0)=0 AND shift_req_pk_id=?", x.p("shiftReqPkId")); if (a == null) return fail(out, "Accomdation Shift Details are not Found"); ok(out); out.put("accomShiftRequest", a); return true; }
            case "/getHodAccomdationList": ok(out); out.put("hodList", ents.list(c, "AccomRequest", "hod_name=? AND status IN (1,2,4)", x.p("email"))); return true;
            case "/getShiftHodAccomdationList": ok(out); out.put("hodList", ents.list(c, "ShiftRequest", "hod_name=? AND status IN (1,2,4)", x.p("email"))); return true;
            case "/getaccomodationCounter": return counter(x, out, "accom_request", "accom_req_pk_id", "accomRequestDto", 2, 1);
            case "/getshiftCounter": return counter(x, out, "shift_request", "shift_req_pk_id", "shiftAccomRequest", 1, 2);
            case "/approveReject": return setStatus(x, out, "accom_request", "accom_req_pk_id", "accomRequest", "AccomRequest", longOf(x.body().get("accomReqPkId")), intOf(x.body().get("status")));
            case "/shiftApproveReject": return setStatus(x, out, "shift_request", "shift_req_pk_id", "accomRequest", "ShiftRequest", longOf(x.body().get("shiftReqPkId")), intOf(x.body().get("status")));
            case "/accomApproveReject": return setStatus(x, out, "accom_request", "accom_req_pk_id", "accomRequest", "AccomRequest", longOf(x.p("pkId")), intOf(x.p("status")));
            case "/approveRejectShiftRequest": return setStatus(x, out, "shift_request", "shift_req_pk_id", "shiftRequest", "ShiftRequest", longOf(x.p("pkId")), intOf(x.p("status")));

            // ---- Admin figures
            case "/getTotalNoQuater": ok(out); out.put("quater", n(c, "SELECT COUNT(*) FROM flat WHERE COALESCE(isDeleted,0)=0")); return true;
            case "/getBookedQuater": ok(out); out.put("bookedquater", n(c, "SELECT COUNT(*) FROM flat WHERE COALESCE(isDeleted,0)=0 AND isBooked=1")); return true;
            case "/getVacentQuater": ok(out); out.put("vacentquater", n(c, "SELECT COUNT(*) FROM flat WHERE COALESCE(isDeleted,0)=0 AND COALESCE(isBooked,0)<>1")); return true;
            case "/getComplaint": ok(out); out.put("complaint", n(c, "SELECT COUNT(*) FROM complaint WHERE COALESCE(isDeleted,0)=0")); return true;
            case "/getaccomodationCounter1": ok(out); out.put("accomRequest", n(c, "SELECT COUNT(*) FROM accommodation_allotment WHERE COALESCE(is_deleted,0)=0")); return true;
            case "/getbookedaccomodationlist": ok(out); out.put("allotment", ents.first(c, "Allotment", "COALESCE(is_allocated,0)=0 ORDER BY allotment_pk_id")); return true;
            case "/getvacantaccomodationlist": ok(out); out.put("vacent", ents.first(c, "Allotment", "COALESCE(is_allocated,0)=1 ORDER BY allotment_pk_id")); return true;
            case "/getallaccomodationlist": ok(out); out.put("allotment", ents.first(c, "Allotment", "COALESCE(is_deleted,0)=0")); return true;
            case "/getaccomdetails": ok(out); out.put("allotment", ents.first(c, "Allotment", "COALESCE(is_deleted,0)=0 AND allotment_pk_id=?", x.p("allotmentPkId"))); return true;

            // ---- Cleanliness check (photo of the home once a month)
            case "/cleanDocumentUpload": return cleanUpload(x, out);
            case "/getCleanlinessList": return cleanList(x, out);
            case "/checkCleanlinessStatusOfMyHouse": return cleanStatus(x, out);
            default: return false;
        }
    }

    private static void ok(Map<String, Object> out) { out.put("success", true); }
    private static boolean fail(Map<String, Object> out, String message) { out.clear(); out.put("success", false); out.put("message", message); return true; }
    private static long n(Connection c, String sql) throws SQLException { try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) { rs.next(); return rs.getLong(1); } }
    private static String today() { return new SimpleDateFormat("dd/MM/yyyy").format(new Date()); }
    private static Integer intOf(Object o) { try { return o == null || o.toString().isBlank() ? null : (int) Double.parseDouble(o.toString()); } catch (NumberFormatException e) { return null; } }
    private static Long longOf(Object o) { try { return o == null || o.toString().isBlank() ? null : (long) Double.parseDouble(o.toString()); } catch (NumberFormatException e) { return null; } }
    private static String s(Object o) { return o == null ? null : o.toString().trim(); }

    // ------------------------------------------------------------------ account

    private boolean login(Ctx x, Map<String, Object> out) throws SQLException {
        String id = x.p("mobile"), pw = x.r.getParameter("password");
        if (pw == null || pw.isEmpty()) return sendOtp(x, id, out);
        Map<String, Object> row = Entities.row(x.c, "SELECT user_pk_id, password FROM user WHERE COALESCE(is_deleted,0)=0 AND (mobile=? OR emp_code=?) ORDER BY user_pk_id DESC LIMIT 1", id, id);
        String hash = row == null ? null : (String) row.get("password");
        boolean good = hash != null && hash.startsWith("$2") && BCrypt.checkpw(pw, hash);
        if (!good) return fail(out, "Your Password is incorrect");
        ok(out); out.put("message", "Your Password is correct"); out.put("user", ents.first(x.c, "User", "user_pk_id=?", row.get("user_pk_id")));
        return true;
    }

    private boolean userDetails(Ctx x, Map<String, Object> out) throws SQLException {
        String emp = x.p("empCode");
        Map<String, Object> u = ents.first(x.c, "User", "COALESCE(is_deleted,0)=0 AND emp_code=?", emp);
        if (u == null) return fail(out, "userDetails  not Found");
        ok(out); out.put("user", u);
        out.put("location", ents.first(x.c, "Location", "location_pk_id=?", String.valueOf(u.get("locationId"))));
        Object dep = ents.first(x.c, "Department", "dept_pk_id=?", String.valueOf(u.get("departmentId")));
        out.put("deptartment", dep);
        out.put("designation", ents.first(x.c, "Designation", "desg_pk_id=?", String.valueOf(u.get("designationId"))));
        Map<String, Object> co = ents.first(x.c, "Company", "company_pk_id=?", String.valueOf(u.get("companyId")));
        if (co == null && u.get("companyId") != null && !String.valueOf(u.get("companyId")).matches("\\d+")) { co = new LinkedHashMap<>(); co.put("companyName", u.get("companyId")); }
        out.put("company", co);
        Map<String, Object> allot = ents.first(x.c, "Allotment", "COALESCE(is_deleted,0)=0 AND emp_code=? AND COALESCE(is_allocated,0)=0", emp);
        out.put("allotment", allot);
        out.put("shiftRequest", allot == null ? null : ents.first(x.c, "ShiftRequest", "COALESCE(isDeleted,0)=0 AND emp_code=? ORDER BY shift_req_pk_id DESC", emp));
        out.put("accomRequest", ents.first(x.c, "AccomRequest", "COALESCE(isDeleted,0)=0 AND emp_code=? AND status NOT IN (11) ORDER BY accom_req_pk_id DESC", emp));
        return true;
    }

    private boolean signUp(Ctx x, Map<String, Object> out) throws SQLException, IOException {
        Map<String, Object> b = x.body();
        String emp = s(b.get("empCode")), mail = s(b.get("username")), mobile = s(b.get("mobile")), name = s(b.get("name"));
        if (emp == null || emp.isEmpty() || name == null || name.isEmpty()) return fail(out, "Sign Up are not Successfully");
        if (Entities.row(x.c, "SELECT user_pk_id FROM user WHERE COALESCE(is_deleted,0)=0 AND (emp_code=? OR (? IS NOT NULL AND user_id=?) OR (? IS NOT NULL AND mobile=?)) LIMIT 1", emp, mail, mail, mobile, mobile) != null)
            return fail(out, "User already exists!");
        Map<String, Object> cols = new LinkedHashMap<>();
        cols.put("employee_code", emp); cols.put("name", name); cols.put("first_name", name); cols.put("last_name", s(b.get("lastName")));
        cols.put("email", mail); cols.put("mobile", mobile); cols.put("DOJ", s(b.get("DOJ"))); cols.put("DOG", s(b.get("DOG")));
        cols.put("gender", s(b.get("gender"))); cols.put("marital_status", s(b.get("maritalStatus")));
        cols.put("hod_emailId", s(b.get("hodEmail"))); cols.put("hod_name", s(b.get("hodName")));
        Map<String, Object> d = Entities.row(x.c, "SELECT desg_pk_id, desg_name FROM designation WHERE desg_pk_id=?", s(b.get("designationId")));
        Map<String, Object> dp = Entities.row(x.c, "SELECT dept_pk_id, dept_name FROM department WHERE dept_pk_id=?", s(b.get("departmentId")));
        if (d != null) { cols.put("designation", d.get("desg_name")); cols.put("designation_fk_id", String.valueOf(d.get("desg_pk_id"))); }
        if (dp != null) { cols.put("department", dp.get("dept_name")); cols.put("department_fk_id", String.valueOf(dp.get("dept_pk_id"))); }
        if (s(b.get("locationId")) != null) cols.put("location_fk_id", s(b.get("locationId")));
        if (s(b.get("companyId")) != null) cols.put("company_fk_id", s(b.get("companyId")));
        String temp = UserOps.tempPassword();
        x.c.setAutoCommit(false);
        try {
            UserOps.insertUser(x.c, cols, Set.of("USER"), temp, "mobile-signup");
            x.c.commit();
        } catch (RuntimeException | SQLException e) { x.c.rollback(); return fail(out, e instanceof RuntimeException ? e.getMessage() : "Sign Up are not Successfully"); }
        Notifier.notify(x.c, emp, false, "SIGNUP", "Your colony portal account", "Your account is created. Employee code: " + emp + ". Temporary password: " + temp + ". Please change it after you sign in.");
        ok(out); out.put("message", "Sign Up Successfully, Your password has been sent into your mail");
        return true;
    }

    private boolean changePassword(Ctx x, Map<String, Object> out) throws SQLException {
        Map<String, Object> row = Entities.row(x.c, "SELECT user_pk_id, password FROM user WHERE COALESCE(is_deleted,0)=0 AND emp_code=?", x.p("empCode"));
        String hash = row == null ? null : (String) row.get("password");
        String np = x.p("newPassword");
        if (hash == null || !hash.startsWith("$2") || !BCrypt.checkpw(x.p("oldPassword"), hash)) return fail(out, "Please enter your correct current password");
        if (np.length() < 8) return fail(out, "The new password must be at least 8 characters.");
        Entities.exec(x.c, "UPDATE user SET password=?, must_change_password=0 WHERE user_pk_id=?", BCrypt.hashpw(np, BCrypt.gensalt(10)), row.get("user_pk_id"));
        ok(out); out.put("message", "Change Password Successfully"); return true;
    }

    private boolean resetPassword(Ctx x, Map<String, Object> out) throws SQLException {
        Map<String, Object> row = Entities.row(x.c, "SELECT user_pk_id, emp_code FROM user WHERE COALESCE(is_deleted,0)=0 AND user_id=?", x.p("userName"));
        if (row == null) return fail(out, "Please enter your valid email.");
        String temp = UserOps.tempPassword();
        Entities.exec(x.c, "UPDATE user SET password=?, must_change_password=1 WHERE user_pk_id=?", BCrypt.hashpw(temp, BCrypt.gensalt(10)), row.get("user_pk_id"));
        Notifier.notify(x.c, String.valueOf(row.get("emp_code")), false, "RESET", "Your colony portal password was reset", "Your new temporary password is " + temp + ". Please change it after you sign in.");
        ok(out); out.put("message", "Reset Password Sent to your mail."); return true;
    }

    // ------------------------------------------------------------------ requests

    private boolean applyAccom(Ctx x, Map<String, Object> out) throws SQLException, IOException {
        Map<String, Object> b = x.body();
        String emp = s(b.get("empCode"));
        if (emp != null && !com.jindal.portal.api.QuarterAccess.allowed(x.c, emp)) return fail(out, "Quarter requests are open only to the employees on the quarter list.");
        Map<String, Object> u = emp == null ? null : Entities.row(x.c, "SELECT user_id, designation, designation_fk_id FROM user WHERE COALESCE(is_deleted,0)=0 AND emp_code=?", emp);
        if (u == null) return fail(out, "User not found");
        b.put("reqDate", today()); b.put("reqBy", u.get("user_id")); b.put("status", 1); b.put("isDeleted", 0);
        b.put("designationName", u.get("designation")); if (u.get("designation_fk_id") != null) b.put("designationId", u.get("designation_fk_id"));
        b.remove("accomReqPkId");
        int id = ents.insert(x.c, "AccomRequest", b);
        Entities.exec(x.c, "UPDATE accom_request SET req_id=? WHERE accom_req_pk_id=? AND req_id IS NULL", "REQ" + id, id);
        Notifier.notify(x.c, emp, true, "REQ" + id, "REQ" + id + ": request submitted", "Your accommodation request REQ" + id + " was received and is pending with your HOD.");
        ok(out); out.put("message", "New Accommodation Request sent Successfully!"); out.put("AccomRequest", ents.first(x.c, "AccomRequest", "accom_req_pk_id=?", id)); return true;
    }

    private boolean applyShift(Ctx x, Map<String, Object> out) throws SQLException, IOException {
        Map<String, Object> b = x.body();
        String emp = s(b.get("empCode"));
        if (emp != null && !com.jindal.portal.api.QuarterAccess.allowed(x.c, emp)) return fail(out, "Shift requests are open only to the employees on the quarter list.");
        Map<String, Object> u = emp == null ? null : Entities.row(x.c, "SELECT user_id FROM user WHERE COALESCE(is_deleted,0)=0 AND emp_code=?", emp);
        if (u == null) return fail(out, "User not found");
        if (Entities.row(x.c, "SELECT 1 AS x FROM accommodation_allotment WHERE COALESCE(is_deleted,0)=0 AND COALESCE(is_allocated,0)=0 AND emp_code=? LIMIT 1", emp) == null)
            return fail(out, "A shifting request needs a quarter that is currently allotted to you.");
        b.put("shiftReqDate", today()); b.put("shiftReqBy", u.get("user_id")); b.put("status", 1); b.put("isDeleted", 0);
        b.remove("shiftReqPkId");
        int id = ents.insert(x.c, "ShiftRequest", b);
        ok(out); out.put("message", "Your Shift request has been sent!"); out.put("shiftRequest", ents.first(x.c, "ShiftRequest", "shift_req_pk_id=?", id)); return true;
    }

    private boolean setStatus(Ctx x, Map<String, Object> out, String table, String idCol, String key, String entity, Long id, Integer status) throws SQLException {
        if (id == null || status == null) return fail(out, "pkId and status are required.");
        if (Entities.exec(x.c, "UPDATE " + table + " SET status=? WHERE " + idCol + "=?", status, id) < 1) return fail(out, "Request not found");
        ok(out); out.put(key, ents.first(x.c, entity, idCol + "=?", id)); return true;
    }

    private boolean counter(Ctx x, Map<String, Object> out, String table, String idCol, String key, int approvedStatus, int pendingStatus) throws SQLException {
        String hod = x.p("hodName");
        Map<String, Object> dto = new LinkedHashMap<>();
        String base = "SELECT COUNT(" + idCol + ") FROM " + table + " WHERE COALESCE(isDeleted,0)=0 AND hod_name=?";
        dto.put("totalCount", count(x.c, base, hod)); dto.put("approvedCount", count(x.c, base + " AND status=" + approvedStatus, hod));
        dto.put("pendingCount", count(x.c, base + " AND status=" + pendingStatus, hod)); dto.put("rejectCount", count(x.c, base + " AND status=4", hod));
        dto.put("message", "Count return Successfully");
        ok(out); out.put(key, dto); return true;
    }

    private static long count(Connection c, String sql, Object p) throws SQLException { Map<String, Object> r = Entities.row(c, sql, p); return r == null ? 0 : ((Number) r.values().iterator().next()).longValue(); }

    // ------------------------------------------------------------------ complaints and files

    private boolean registerComplaint(Ctx x, Map<String, Object> out) throws SQLException, IOException {
        Map<String, Object> b = x.body();
        String emp = s(b.get("empCode"));
        Map<String, Object> u = emp == null ? null : Entities.row(x.c, "SELECT user_pk_id, user_id FROM user WHERE COALESCE(is_deleted,0)=0 AND emp_code=?", emp);
        Map<String, Object> a = emp == null ? null : Entities.row(x.c, "SELECT * FROM accommodation_allotment WHERE COALESCE(is_deleted,0)=0 AND emp_code=? ORDER BY COALESCE(is_allocated,0), allotment_pk_id DESC LIMIT 1", emp);
        Map<String, Object> sub = Entities.row(x.c, "SELECT priority FROM enggsubcategory WHERE enggSubCategory_pk_id=? AND assetCategory_fk_id=?", s(b.get("enggSubCategoryFkId")), s(b.get("assetCategoryFkId")));
        if (u == null || a == null || sub == null) return fail(out, "A quarter allotment (current or earlier) is required to submit a complaint.");
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("remark", b.get("remark")); v.put("complaintFor", b.get("complaintFor")); v.put("empCode", emp);
        v.put("assetCategoryFkId", intOf(b.get("assetCategoryFkId"))); v.put("enggSubCategoryFkId", intOf(b.get("enggSubCategoryFkId")));
        v.put("priorityLevel", sub.get("priority")); v.put("complaintBy", u.get("user_id")); v.put("userFkId", u.get("user_pk_id")); v.put("complaintDate", today());
        v.put("accommId", a.get("accommodation_fk_id")); v.put("subAccommId", a.get("sub_accommodation_fk_id")); v.put("flatId", a.get("flat_fk_id"));
        v.put("floorId", a.get("floo_fk_id")); v.put("towerId", a.get("tower_fk_id")); v.put("status", 7); v.put("isDeleted", 0);
        int id = ents.insert(x.c, "Complaint", v);
        ok(out); out.put("message", "Complaint has been registered successfully."); out.put("complaintId", id); out.put("refNo", "TMP/" + id); return true;
    }

    private boolean feedback(Ctx x, Map<String, Object> out) throws SQLException, IOException {
        Map<String, Object> b = x.body();
        Long cid = longOf(b.get("complaintFkId"));
        if (cid == null) return fail(out, "complaintFkId is required.");
        if ("true".equalsIgnoreCase(s(b.get("reopen")))) {
            Entities.exec(x.c, "UPDATE complaint SET complaint_status=24, status=7 WHERE complaint_pk_id=?", cid);
            ok(out); out.put("message", "Your complaint successfully reopened!"); return true;
        }
        if (s(b.get("rating")) == null) return fail(out, "rating is required.");
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("rating", s(b.get("rating"))); v.put("comment", s(b.get("comment"))); v.put("complaintFkId", cid); v.put("createdDate", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()));
        int id = ents.insert(x.c, "Feedback", v);
        Entities.exec(x.c, "UPDATE complaint SET rating1=? WHERE complaint_pk_id=?", s(b.get("rating")), cid);
        ok(out); out.put("message", "Feedback submitted successfully!"); out.put("Feedback", ents.first(x.c, "Feedback", "feedback_pk_id=?", id)); return true;
    }

    private static String ext(byte[] b) {
        if (b.length > 4 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F') return "pdf";
        if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return "jpg";
        if (b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "png";
        return null;
    }

    /** Stores the uploaded part under documents.basePath/YYYYMM and returns {relative path, display name}. */
    private String[] store(Part part, String tag) throws IOException {
        String base = db.property("documents.basePath");
        if (base == null) throw new BadInput("File storage is not configured on this server.");
        byte[] data; try (InputStream in = part.getInputStream()) { data = in.readNBytes(5 * 1024 * 1024 + 1); }
        if (data.length > 5 * 1024 * 1024) throw new BadInput("The file must be 5 MB or smaller.");
        String e = ext(data);
        if (e == null) throw new BadInput("Only PDF, JPG or PNG files can be uploaded.");
        Path root = Paths.get(base).toAbsolutePath().normalize();
        String rel = new SimpleDateFormat("yyyyMM").format(new Date()) + "/m" + tag + "-" + System.currentTimeMillis() + "." + e;
        Path t = root.resolve(rel).normalize();
        if (!t.startsWith(root)) throw new BadInput("Invalid file path.");
        Files.createDirectories(t.getParent()); Files.write(t, data);
        String name = part.getSubmittedFileName() == null ? "file." + e : part.getSubmittedFileName().replaceAll("[^A-Za-z0-9._ -]", "_");
        return new String[]{rel, name};
    }

    private Part file(Ctx x) throws IOException {
        try { return x.r.getPart("file"); } catch (ServletException | IllegalStateException e) { throw new BadInput("The file is too large (5 MB at most)."); }
    }

    private boolean documentUpload(Ctx x, Map<String, Object> out) throws SQLException, IOException {
        Part part = file(x);
        String type = x.p("type").toLowerCase(Locale.ROOT), id = x.p("id");
        if (part == null || part.getSize() == 0) return fail(out, "Choose a file.");
        String table, idCol, sql; Object[] args;
        switch (type) {
            case "profilepic": {
                Map<String, Object> u = Entities.row(x.c, "SELECT user_pk_id FROM user WHERE COALESCE(is_deleted,0)=0 AND emp_code=?", id);
                if (u == null) return fail(out, "User not Found");
                String[] f = store(part, "p" + id);
                Entities.exec(x.c, "UPDATE user SET image_path=? WHERE user_pk_id=?", f[0], u.get("user_pk_id"));
                ok(out); out.put("message", "File Uploaded"); return true;
            }
            case "complaint": table = "complaint"; idCol = "complaint_pk_id"; sql = "INSERT INTO complaint_documents (complaint_fk_id, doc_name, doc_path) VALUES (?,?,?)"; break;
            case "accom": table = "accom_request"; idCol = "accom_req_pk_id"; sql = "INSERT INTO request_documents (request_fk_id, doc_name, doc_path) VALUES (?,?,?)"; break;
            case "shift": table = "shift_request"; idCol = "shift_req_pk_id"; sql = "INSERT INTO shift_req_documents (shift_request_fk_id, doc_name, doc_path) VALUES (?,?,?)"; break;
            default: return fail(out, "type must be profilePic, complaint, accom or shift.");
        }
        if (Entities.row(x.c, "SELECT 1 AS x FROM " + table + " WHERE " + idCol + "=?", id) == null) return fail(out, "Record not Found");
        String[] f = store(part, type + id);
        Entities.exec(x.c, sql, Long.parseLong(id), f[1], f[0]);
        ok(out); out.put("message", "File Uploaded"); return true;
    }

    // ------------------------------------------------------------------ cleanliness check

    private boolean cleanUpload(Ctx x, Map<String, Object> out) throws SQLException, IOException {
        Part part = file(x);
        Map<String, Object> d = MiniJson.object(x.p("data").isEmpty() ? "{}" : x.p("data"));
        String me = s(d.get("myEmpId"));
        if (part == null || part.getSize() == 0 || me == null) return fail(out, "Choose a file and send your employee id (myEmpId).");
        String[] f = store(part, "c" + me);
        d.put("filePath", f[0]); d.put("fileName", f[1]); d.put("createdDate", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()));
        ents.insert(x.c, "CleanDocument", d);
        ok(out); out.put("message", "File Uploaded"); return true;
    }

    private boolean cleanList(Ctx x, Map<String, Object> out) throws SQLException {
        String emp = x.p("empCode");
        if (Entities.row(x.c, "SELECT 1 AS x FROM user WHERE COALESCE(is_deleted,0)=0 AND emp_code=?", emp) == null) return fail(out, "userDetails  not Found");
        ok(out); out.put("cleanDoc", ents.list(x.c, "CleanDocument", "clean_pk_id IN (SELECT MAX(clean_pk_id) FROM clean_document WHERE emp_id_1=? OR emp_id_2=? OR emp_id_3=? OR my_emp_id=? GROUP BY YEAR(created_date), MONTH(created_date))", emp, emp, emp, emp)); return true;
    }

    private boolean cleanStatus(Ctx x, Map<String, Object> out) throws SQLException {
        String emp = x.p("empCode");
        boolean user = Entities.row(x.c, "SELECT 1 AS x FROM user WHERE COALESCE(is_deleted,0)=0 AND emp_code=?", emp) != null;
        out.put("success", user);
        if (!user) { out.put("houseAlloted", false); out.put("cleanlinessFileUploded", false); out.put("message", "user details not Found"); return true; }
        out.put("houseAlloted", Entities.row(x.c, "SELECT 1 AS x FROM accommodation_allotment WHERE COALESCE(is_deleted,0)=0 AND emp_code=? AND COALESCE(is_allocated,0)=0 LIMIT 1", emp) != null);
        out.put("cleanlinessFileUploded", Entities.row(x.c, "SELECT 1 AS x FROM clean_document WHERE (emp_id_1=? OR emp_id_2=? OR emp_id_3=? OR my_emp_id=?) AND YEAR(created_date)=YEAR(CURDATE()) AND MONTH(created_date)=MONTH(CURDATE()) LIMIT 1", emp, emp, emp, emp) != null);
        out.put("message", "user details  Found"); return true;
    }

    // ------------------------------------------------------------------ OTP login, deleteUser, cross-plant cleanliness (as in the old app)

    private static java.util.Properties conf(String name) {
        java.util.Properties p = new java.util.Properties(); String base = System.getProperty("catalina.base");
        if (base == null) return p;
        try (InputStream in = Files.newInputStream(Paths.get(base, "conf", name))) { p.load(in); } catch (IOException e) { /* not configured */ }
        return p;
    }

    /** loginUser without a password: SMS a 4-digit OTP to a registered mobile. Unlike the old app the OTP is NOT returned in the response. */
    private boolean sendOtp(Ctx x, String mobile, Map<String, Object> out) throws SQLException {
        Map<String, Object> u = Entities.row(x.c, "SELECT user_pk_id FROM user WHERE COALESCE(is_deleted,0)=0 AND mobile=? ORDER BY user_pk_id DESC LIMIT 1", mobile);
        if (u == null) return fail(out, "Your Mobile no is not registered.");
        java.util.Properties sms = conf("portal-sms.properties");
        if (sms.getProperty("smsUrl") == null || sms.getProperty("apikey") == null) return fail(out, "OTP login is not set up on the server (conf/portal-sms.properties). Please sign in with your password.");
        String otp = String.format("%04d", new java.security.SecureRandom().nextInt(10000));
        Entities.exec(x.c, "INSERT INTO mobile_otp (mobile_User_pin, user_fk_id, mobile_no, otp_created_date) VALUES (?,?,?,NOW())", otp, u.get("user_pk_id"), mobile);
        try {
            String enc = java.net.URLEncoder.encode("Dear User, Please find the OTP for login: " + otp + ". Regards TMS", "UTF-8");
            String url = sms.getProperty("smsUrl") + "&sendername=" + sms.getProperty("sender", "") + "&numbers=" + java.net.URLEncoder.encode(mobile, "UTF-8") + "&message=" + enc
                    + "&smstype=" + sms.getProperty("sms", "") + "&apikey=" + sms.getProperty("apikey");
            java.net.http.HttpResponse<String> r = java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).timeout(java.time.Duration.ofSeconds(15)).GET().build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() >= 400) return fail(out, "The OTP SMS could not be sent.");
        } catch (Exception e) { return fail(out, "The OTP SMS could not be sent."); }
        ok(out); out.put("message", "Your Otp send Successfully to " + mobile + ""); return true;
    }

    /** verifyUser: body {mobUserId (the OTP), mobileNo}. The OTP is valid 10 minutes and works once. */
    private boolean verifyOtp(Ctx x, Map<String, Object> out) throws SQLException, IOException {
        String otp = s(x.body().get("mobUserId")), mobile = s(x.body().get("mobileNo"));
        if (otp == null || mobile == null) return fail(out, "Verify Not Successfully.");
        Map<String, Object> o = Entities.row(x.c, "SELECT mobile_user_pk_id FROM mobile_otp WHERE mobile_User_pin=? AND mobile_no=? AND otp_created_date > NOW() - INTERVAL 10 MINUTE ORDER BY mobile_user_pk_id DESC LIMIT 1", otp, mobile);
        Map<String, Object> u = o == null ? null : ents.first(x.c, "User", "COALESCE(is_deleted,0)=0 AND mobile=?", mobile);
        if (u == null) return fail(out, "Verify Not Successfully.");
        Entities.exec(x.c, "DELETE FROM mobile_otp WHERE mobile_no=?", mobile);
        ok(out); out.put("user", u); out.put("message", " Verify Successfully."); return true;
    }

    /** deleteUser (as old): marks the user with this mobile number deleted. Reversible (is_deleted back to 0). */
    private boolean deleteUser(Ctx x, Map<String, Object> out) throws SQLException {
        String mobile = x.p("mobile");
        if (mobile.isEmpty() || Entities.exec(x.c, "UPDATE user SET is_deleted=1 WHERE mobile=? AND COALESCE(is_deleted,0)=0", mobile) < 1) return fail(out, "User has been  not Found");
        ok(out); out.put("Message", "User has been deleted successfully"); return true;
    }

    /** Asks the user's own plant (domain table) whether their house is clean-checked. */
    private boolean cleanGlobal(Ctx x, Map<String, Object> out) throws SQLException {
        Map<String, Object> g = Entities.row(x.c, "SELECT emp_code, location_name FROM global_user WHERE COALESCE(is_deleted,0)=0 AND global_id=? LIMIT 1", x.p("globalId"));
        Map<String, Object> d = g == null ? null : Entities.row(x.c, "SELECT domain_url FROM domain WHERE domain_name=? LIMIT 1", g.get("location_name"));
        if (d == null) { out.put("message", "user details  not found"); out.put("houseAlloted", false); out.put("cleanlinessFileUploded", false); return true; }
        try {
            String url = d.get("domain_url") + "checkCleanlinessStatusOfMyHouse.jisl?empCode=" + java.net.URLEncoder.encode(String.valueOf(g.get("emp_code")), "UTF-8");
            java.net.http.HttpResponse<String> r = java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).timeout(java.time.Duration.ofSeconds(15)).GET().build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            Map<String, Object> j = MiniJson.object(r.body());
            out.put("houseAlloted", j.get("houseAlloted")); out.put("cleanlinessFileUploded", j.get("cleanlinessFileUploded")); out.put("message", j.get("message"));
        } catch (Exception e) { out.put("message", "user details  not found"); out.put("houseAlloted", false); out.put("cleanlinessFileUploded", false); }
        return true;
    }

    // ------------------------------------------------------------------ entity mapping (names of the original Hibernate entities)

    /** Reads mobile-entities.txt (entity -> table, property -> column / formula) and turns rows into the old entity JSON. */
    static final class Entities {
        private final Map<String, String> tables = new HashMap<>();
        private final Map<String, List<String[]>> defs = new HashMap<>();        // entity -> {prop, javaType, column|-, formula|-}
        private final Map<String, List<String[]>> resolved = new HashMap<>();    // entity -> {prop, selectExpr, column|null}

        Entities() {
            try (InputStream in = MobileServlet.class.getClassLoader().getResourceAsStream("mobile-entities.txt")) {
                for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                    String[] p = line.split("\t", -1);
                    if (p[0].equals("E")) tables.put(p[1], p[2].trim());
                    else if (p[0].equals("F")) defs.computeIfAbsent(p[1], k -> new ArrayList<>()).add(new String[]{p[2], p[3], p[4], p[5].trim()});
                }
            } catch (IOException | RuntimeException e) { throw new IllegalStateException("mobile-entities.txt is missing", e); }
        }

        private static String snake(String s) { return s.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT); }

        private synchronized List<String[]> resolve(Connection c, String entity) throws SQLException {
            List<String[]> r = resolved.get(entity);
            if (r != null) return r;
            String table = tables.get(entity);
            if (table == null) throw new IllegalArgumentException("Unknown entity " + entity);
            Map<String, String> cols = new HashMap<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT column_name FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ?")) {
                ps.setString(1, table);
                try (ResultSet rs = ps.executeQuery()) { while (rs.next()) cols.put(rs.getString(1).toLowerCase(Locale.ROOT), rs.getString(1)); }
            }
            r = new ArrayList<>();
            for (String[] f : defs.getOrDefault(entity, List.of())) {
                if (f[0].equals("password")) continue;
                String expr = null, col = null;
                if (!f[3].equals("-")) {
                    expr = f[3];
                    try (Statement st = c.createStatement()) { st.setMaxRows(1); st.executeQuery("SELECT " + expr + " FROM " + table + " LIMIT 1").close(); } catch (SQLException e) { continue; }
                } else {
                    for (String cand : new String[]{f[2].equals("-") ? f[0] : f[2], f[0], snake(f[0])}) { if (cols.containsKey(cand.toLowerCase(Locale.ROOT))) { col = cols.get(cand.toLowerCase(Locale.ROOT)); break; } }
                    if (col == null) continue;
                    expr = "`" + col + "`";
                }
                r.add(new String[]{f[0], expr, col});
            }
            resolved.put(entity, r);
            return r;
        }

        List<Map<String, Object>> list(Connection c, String entity, String where, Object... args) throws SQLException {
            List<String[]> f = resolve(c, entity);
            StringBuilder sb = new StringBuilder("SELECT ");
            for (int i = 0; i < f.size(); i++) sb.append(i > 0 ? ", " : "").append(f.get(i)[1]).append(" AS `p").append(i).append('`');
            sb.append(" FROM ").append(tables.get(entity)).append(" WHERE ").append(where);
            List<Map<String, Object>> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sb.toString())) {
                for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        for (int i = 0; i < f.size(); i++) m.put(f.get(i)[0], plain(rs.getObject(i + 1)));
                        out.add(m);
                    }
                }
            }
            return out;
        }

        Map<String, Object> first(Connection c, String entity, String where, Object... args) throws SQLException {
            List<Map<String, Object>> l = list(c, entity, where + " LIMIT 1", args);
            return l.isEmpty() ? null : l.get(0);
        }

        /** Inserts the given properties (names of the old entity) as columns; formula and unknown properties are ignored. */
        int insert(Connection c, String entity, Map<String, Object> values) throws SQLException {
            List<String> cols = new ArrayList<>(); List<Object> args = new ArrayList<>();
            for (String[] f : resolve(c, entity)) {
                if (f[2] == null || !values.containsKey(f[0])) continue;
                Object v = values.get(f[0]);
                cols.add("`" + f[2] + "`"); args.add(v instanceof Map || v instanceof List ? null : v);
            }
            if (cols.isEmpty()) throw new BadInput("Nothing to save.");
            String sql = "INSERT INTO " + tables.get(entity) + " (" + String.join(",", cols) + ") VALUES (" + "?,".repeat(cols.size() - 1) + "?)";
            try (PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
                ps.executeUpdate();
                try (ResultSet k = ps.getGeneratedKeys()) { return k.next() ? k.getInt(1) : 0; }
            }
        }

        static Map<String, Object> row(Connection c, String sql, Object... args) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return null;
                    ResultSetMetaData md = rs.getMetaData(); Map<String, Object> m = new LinkedHashMap<>();
                    for (int i = 1; i <= md.getColumnCount(); i++) m.put(md.getColumnLabel(i), plain(rs.getObject(i)));
                    return m;
                }
            }
        }

        static int exec(Connection c, String sql, Object... args) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement(sql)) { for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]); return ps.executeUpdate(); }
        }

        private static Object plain(Object o) {
            if (o == null || o instanceof Number || o instanceof Boolean || o instanceof String) return o;
            return o.toString();
        }
    }

    // ------------------------------------------------------------------ tiny JSON reader (request bodies only)

    static final class MiniJson {
        private final String s; private int i;
        private MiniJson(String s) { this.s = s; }

        static Map<String, Object> object(String text) {
            MiniJson j = new MiniJson(text);
            j.ws();
            Object v = j.value();
            if (!(v instanceof Map)) throw new BadInput("The request body must be a JSON object.");
            @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) v;
            return m;
        }

        private void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        private BadInput bad() { return new BadInput("The request body is not valid JSON."); }

        private Object value() {
            ws();
            if (i >= s.length()) throw bad();
            char ch = s.charAt(i);
            if (ch == '{') {
                i++; Map<String, Object> m = new LinkedHashMap<>(); ws();
                if (s.charAt(i) == '}') { i++; return m; }
                while (true) {
                    ws(); String k = str(); ws();
                    if (s.charAt(i++) != ':') throw bad();
                    m.put(k, value()); ws();
                    char d = s.charAt(i++);
                    if (d == '}') return m;
                    if (d != ',') throw bad();
                }
            }
            if (ch == '[') {
                i++; List<Object> l = new ArrayList<>(); ws();
                if (s.charAt(i) == ']') { i++; return l; }
                while (true) {
                    l.add(value()); ws();
                    char d = s.charAt(i++);
                    if (d == ']') return l;
                    if (d != ',') throw bad();
                }
            }
            if (ch == '"') return str();
            int st = i;
            while (i < s.length() && ",}] \t\r\n".indexOf(s.charAt(i)) < 0) i++;
            String t = s.substring(st, i);
            if (t.equals("null")) return null;
            if (t.equals("true")) return Boolean.TRUE;
            if (t.equals("false")) return Boolean.FALSE;
            try { return t.contains(".") || t.contains("e") || t.contains("E") ? (Object) Double.valueOf(t) : (Object) Long.valueOf(t); } catch (NumberFormatException e) { throw bad(); }
        }

        private String str() {
            if (s.charAt(i) != '"') throw bad();
            i++; StringBuilder b = new StringBuilder();
            while (true) {
                if (i >= s.length()) throw bad();
                char ch = s.charAt(i++);
                if (ch == '"') return b.toString();
                if (ch != '\\') { b.append(ch); continue; }
                char e = s.charAt(i++);
                switch (e) {
                    case 'n': b.append('\n'); break; case 't': b.append('\t'); break; case 'r': b.append('\r'); break;
                    case 'b': b.append('\b'); break; case 'f': b.append('\f'); break;
                    case 'u': b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; break;
                    default: b.append(e);
                }
            }
        }
    }
}
