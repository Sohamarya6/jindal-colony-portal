package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import com.jindal.portal.api.UserOps;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Super Admin: adds employees that exist in the company HR system (SuccessFactors through the integration suite) but not in this portal.
 * {@code POST /api/sync/employees?confirm=0} (default) only lists what would be added; {@code confirm=1} adds them.
 *
 * <p>Differences from the original sync: it needs a signed-in Super Admin (the original was an open URL), the credentials come from
 * {@code conf/portal-sf.properties} (never from source code), the connection is verified TLS, and a new user gets NO usable password:
 * they sign in through single sign-on or after a User Admin resets the password. Existing users are never changed.
 *
 * <p>conf/portal-sf.properties (or -Dportal.sf.config=path): sf.tokenUrl, sf.clientId, sf.clientSecret, sf.employeeUrl.
 */
@WebServlet(name = "SfSyncServlet", urlPatterns = "/api/sync/*")
public class SfSyncServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;

    private static Properties settings() {
        String p = System.getProperty("portal.sf.config");
        if (p == null || p.isBlank()) { String base = System.getProperty("catalina.base"); if (base != null) p = base + "/conf/portal-sf.properties"; }
        Path f = p == null ? null : Paths.get(p.trim());
        if (f == null || !Files.isReadable(f)) throw fail(503, "Employee sync is not set up: conf/portal-sf.properties was not found on the server.");
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(f)) { props.load(in); } catch (IOException e) { throw fail(503, "conf/portal-sf.properties could not be read."); }
        for (String k : new String[]{"sf.tokenUrl", "sf.clientId", "sf.clientSecret", "sf.employeeUrl"})
            if (props.getProperty(k, "").isBlank()) throw fail(503, "conf/portal-sf.properties is missing " + k + ".");
        return props;
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            if (!p.isAdmin()) throw fail(403, "Super Admin access is required.");
            if (!"/employees".equals(request.getPathInfo())) throw fail(404, "Unknown sync.");
            boolean confirm = "1".equals(param(request, "confirm"));
            List<Map<String, Object>> rows = fetch(settings());
            List<Map<String, Object>> report = new ArrayList<>();
            int added = 0, existing = 0, skipped = 0;
            if (confirm) c.setAutoCommit(false);
            try {
                for (Map<String, Object> r : rows) {
                    String id = str(r.get("EmployeeID")), mail = str(r.get("OfficialEmail")), name = str(r.get("FullName"));
                    if (id.isEmpty() || name.isEmpty() || !mail.matches(UserOps.EMAIL_RE) || mail.toLowerCase().endsWith("@dummy.com")) { skipped++; continue; }
                    if (count(c, "SELECT COUNT(*) FROM user WHERE is_deleted = 0 AND (emp_code = ? OR LOWER(user_id) = LOWER(?) OR LOWER(email) = LOWER(?))", id, mail, mail) > 0) { existing++; continue; }
                    Map<String, Object> cols = new LinkedHashMap<>();
                    cols.put("employee_code", id); cols.put("name", name); cols.put("first_name", name); cols.put("email", mail);
                    cols.put("designation", blank(str(r.get("EmployeeSubGroup")))); cols.put("department", blank(str(r.get("DepartmentLabel"))));
                    Map<String, Object> co = one(c, "SELECT company_pk_id AS id FROM company WHERE COALESCE(is_Deleted,0)=0 AND LOWER(TRIM(company_name)) = LOWER(?) LIMIT 1", str(r.get("CompanyNameLabel")));
                    if (co != null) cols.put("company_fk_id", String.valueOf(co.get("id")));
                    Map<String, Object> lo = one(c, "SELECT location_pk_id AS id FROM location WHERE COALESCE(is_Deleted,0)=0 AND LOWER(TRIM(location_name)) = LOWER(?) LIMIT 1", str(r.get("LocationGroup")));
                    if (lo != null) cols.put("location_fk_id", String.valueOf(lo.get("id")));
                    if (confirm) {
                        int uid = UserOps.insertUser(c, cols, Set.of("USER"), UserOps.tempPassword(), "sf-sync");
                        update(c, "UPDATE user SET password = '!' WHERE user_pk_id = ?", uid);   // never matches a BCrypt check: sign in via SSO or after a reset
                    }
                    added++;
                    if (report.size() < 200) report.add(map("employeeCode", id, "name", name, "email", mail));
                }
                if (confirm) c.commit();
            } catch (RuntimeException | SQLException e) {
                if (confirm) c.rollback();
                throw e;
            }
            return map("confirmed", confirm, "fromHr", rows.size(), "toAdd", added, "alreadyInPortal", existing, "skipped", skipped, "sample", report);
        });
    }

    private static String str(Object o) { return o == null ? "" : o.toString().trim(); }
    private static String blank(String s) { return s.isEmpty() ? null : s; }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> fetch(Properties s) {
        try {
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
            String basic = Base64.getEncoder().encodeToString((s.getProperty("sf.clientId") + ":" + s.getProperty("sf.clientSecret")).getBytes(StandardCharsets.UTF_8));
            HttpResponse<String> tok = http.send(HttpRequest.newBuilder(URI.create(s.getProperty("sf.tokenUrl"))).timeout(Duration.ofSeconds(30))
                    .header("Authorization", "Basic " + basic).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("grant_type=" + URLEncoder.encode("client_credentials", "UTF-8"))).build(), HttpResponse.BodyHandlers.ofString());
            if (tok.statusCode() != 200) throw fail(502, "The HR system refused the sign-in (HTTP " + tok.statusCode() + ").");
            String token = str(MobileServlet.MiniJson.object(tok.body()).get("access_token"));
            if (token.isEmpty()) throw fail(502, "The HR system returned no access token.");
            LocalDate now = LocalDate.now();
            HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(s.getProperty("sf.employeeUrl"))).timeout(Duration.ofSeconds(120))
                    .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"year\":\"" + now.getYear() + "\",\"month\":\"" + now.getMonthValue() + "\"}")).build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) throw fail(502, "The HR system returned HTTP " + res.statusCode() + ".");
            Object list = MobileServlet.MiniJson.object(res.body()).get("Row");
            if (!(list instanceof List)) throw fail(502, "The HR system answer has no employee list.");
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object o : (List<Object>) list) if (o instanceof Map) out.add((Map<String, Object>) o);
            return out;
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (e instanceof ApiException) throw (ApiException) e;
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw fail(502, "The HR system could not be reached.");
        }
    }
}
