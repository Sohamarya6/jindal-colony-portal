package com.jindal.portal.api;

import com.jindal.portal.security.DatabaseConfig;
import com.jindal.portal.security.Principal;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Shared plumbing for JSON API servlets: authenticated principal, JDBC helpers
 * built exclusively on PreparedStatement, paging/search parameters and
 * consistent JSON error responses.
 */
public abstract class ApiServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    protected static final int MAX_PAGE_SIZE = 100;
    protected transient DatabaseConfig databaseConfig;

    /** Thrown to abort a request with an HTTP status and user-facing message. */
    public static final class ApiException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final int status;
        public ApiException(int status, String message) { super(message); this.status = status; }
    }

    @FunctionalInterface
    protected interface Handler {
        Object handle(Connection connection, Principal principal) throws SQLException, IOException;
    }

    @Override
    public void init() throws ServletException {
        databaseConfig = DatabaseConfig.load(getClass().getClassLoader());
        Notifier.use(databaseConfig);
    }

    protected void respond(HttpServletRequest request, HttpServletResponse response, Handler handler) throws IOException {
        response.setContentType("application/json;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        Principal principal = (Principal) request.getAttribute(Principal.ATTRIBUTE);
        if (principal == null) {
            error(response, 401, "Your session has expired. Please sign in again.");
            return;
        }
        try (Connection connection = databaseConfig.openConnection()) {
            Object result = handler.handle(connection, principal);
            if (result != null && !response.isCommitted()) {
                response.getWriter().write(Json.write(result));
            }
        } catch (ApiException exception) {
            error(response, exception.status, exception.getMessage());
        } catch (SQLException exception) {
            getServletContext().log(getClass().getSimpleName() + " database error", exception);
            error(response, 503, "The portal database is temporarily unavailable. Please try again.");
        }
    }

    protected static void error(HttpServletResponse response, int status, String message) throws IOException {
        if (response.isCommitted()) return;
        response.resetBuffer();
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message);
        response.getWriter().write(Json.write(body));
    }

    protected static ApiException fail(int status, String message) { return new ApiException(status, message); }

    // ---------- JDBC helpers ----------

    protected static List<Map<String, Object>> rows(Connection c, String sql, List<Object> params) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            bind(statement, params);
            try (ResultSet rs = statement.executeQuery()) {
                ResultSetMetaData md = rs.getMetaData();
                List<Map<String, Object>> out = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= md.getColumnCount(); i++) {
                        Object value = rs.getObject(i);
                        if (value instanceof java.sql.Timestamp || value instanceof java.sql.Date || value instanceof java.time.temporal.Temporal) value = String.valueOf(value);
                        if (value instanceof String) value = ((String) value).trim();
                        if (value instanceof Long && ((Long) value) <= Integer.MAX_VALUE && ((Long) value) >= Integer.MIN_VALUE) value = ((Long) value).intValue();
                        if (value instanceof java.math.BigDecimal) value = ((java.math.BigDecimal) value).doubleValue();
                        if (value instanceof java.math.BigInteger) value = ((java.math.BigInteger) value).longValue();
                        row.put(md.getColumnLabel(i), value);
                    }
                    out.add(row);
                }
                return out;
            }
        }
    }

    protected static List<Map<String, Object>> rows(Connection c, String sql, Object... params) throws SQLException {
        return rows(c, sql, java.util.Arrays.asList(params));
    }

    protected static Map<String, Object> one(Connection c, String sql, List<Object> params) throws SQLException {
        List<Map<String, Object>> list = rows(c, sql, params);
        return list.isEmpty() ? null : list.get(0);
    }

    protected static Map<String, Object> one(Connection c, String sql, Object... params) throws SQLException {
        List<Map<String, Object>> list = rows(c, sql, params);
        return list.isEmpty() ? null : list.get(0);
    }

    protected static int count(Connection c, String sql, List<Object> params) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            bind(statement, params);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    protected static int count(Connection c, String sql, Object... params) throws SQLException {
        return count(c, sql, java.util.Arrays.asList(params));
    }

    protected static int update(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            bind(statement, java.util.Arrays.asList(params));
            return statement.executeUpdate();
        }
    }

    protected static int insert(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement(sql, PreparedStatement.RETURN_GENERATED_KEYS)) {
            bind(statement, java.util.Arrays.asList(params));
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                return keys.next() ? keys.getInt(1) : 0;
            }
        }
    }

    private static void bind(PreparedStatement statement, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            Object value = params.get(i);
            if (value == null) statement.setNull(i + 1, java.sql.Types.VARCHAR);
            else if (value instanceof Integer) statement.setInt(i + 1, (Integer) value);
            else statement.setString(i + 1, String.valueOf(value));
        }
    }

    // ---------- request helpers ----------

    protected static String param(HttpServletRequest request, String name) {
        String value = request.getParameter(name);
        return value == null ? "" : value.trim();
    }

    /** Required text parameter with database length limit. */
    protected static String text(HttpServletRequest request, String name, String label, int max, boolean required) {
        String value = param(request, name);
        if (required && value.isEmpty()) throw fail(400, label + " is required.");
        if (value.length() > max) throw fail(400, label + " must be " + max + " characters or fewer.");
        return value.isEmpty() ? null : value;
    }

    protected static int intParam(HttpServletRequest request, String name, int fallback) {
        try { return Integer.parseInt(param(request, name)); } catch (NumberFormatException e) { return fallback; }
    }

    protected static int page(HttpServletRequest request) { return Math.max(1, intParam(request, "page", 1)); }

    protected static int pageSize(HttpServletRequest request) {
        return Math.min(MAX_PAGE_SIZE, Math.max(1, intParam(request, "pageSize", 10)));
    }

    /** Parses a comma separated list of status codes (digits only). */
    protected static List<Integer> statusList(HttpServletRequest request) {
        List<Integer> out = new ArrayList<>();
        for (String part : param(request, "status").split(",")) {
            if (part.matches("\\d{1,3}")) out.add(Integer.parseInt(part));
        }
        return out;
    }

    protected static String placeholders(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(i == 0 ? "?" : ",?");
        return sb.toString();
    }

    /** Numeric id at the end of the path info, e.g. /123 or REQ123. */
    protected static int pathId(HttpServletRequest request) {
        String path = request.getPathInfo();
        if (path == null) return 0;
        String digits = path.replaceAll("^/[A-Za-z]*", "");
        return digits.matches("\\d{1,10}") ? Integer.parseInt(digits) : 0;
    }

    protected static String today() { return new SimpleDateFormat("dd/MM/yyyy").format(new Date()); }

    /** Standard paged envelope. */
    protected static Map<String, Object> paged(List<Map<String, Object>> rows, int total, int page, int size, String view) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("view", view);
        out.put("total", total);
        out.put("page", page);
        out.put("pageSize", size);
        out.put("rows", rows);
        return out;
    }

    protected static Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) out.put(String.valueOf(pairs[i]), pairs[i + 1]);
        return out;
    }

    /** Reads search text as a LIKE pattern with wildcards escaped. */
    protected static String like(String search) {
        return "%" + search.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    /** STR_TO_DATE expression for the legacy dd/MM/yyyy varchar date columns. */
    protected static String dateExpr(String column) {
        return "STR_TO_DATE(" + column + ", '%d/%m/%Y')";
    }
}
