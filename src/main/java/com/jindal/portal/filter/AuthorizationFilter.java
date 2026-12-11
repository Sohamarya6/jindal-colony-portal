package com.jindal.portal.filter;

import com.jindal.portal.security.DatabaseConfig;
import com.jindal.portal.security.PortalRole;
import com.jindal.portal.security.Principal;
import com.jindal.portal.security.RoleRepository;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Set;
import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.annotation.WebFilter;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;

/**
 * Authenticates every non-public request from the server-side session, reloads
 * the employee's roles from the database on each request (so revoked roles take
 * effect immediately) and exposes a {@link Principal} to servlets and JSPs.
 */
@WebFilter("/*")
public class AuthorizationFilter implements Filter {
    public static final String EMPLOYEE_CODE_ATTRIBUTE = "authenticatedEmployeeCode";
    public static final String ROLES_ATTRIBUTE = "authenticatedRoles";
    /** Mutating API calls must carry this header; browsers cannot add it cross-site without CORS approval. */
    public static final String CSRF_HEADER = "X-Portal-Request";
    private DatabaseConfig databaseConfig;

    @Override
    public void init(FilterConfig filterConfig) throws ServletException {
        databaseConfig = DatabaseConfig.load(filterConfig.getServletContext().getClassLoader());
    }

    @Override
    public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest request = (HttpServletRequest) servletRequest;
        HttpServletResponse response = (HttpServletResponse) servletResponse;
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "SAMEORIGIN");
        response.setHeader("Referrer-Policy", "same-origin");
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (isPublic(path)) {
            chain.doFilter(request, response);
            return;
        }
        response.setHeader("Cache-Control", "no-store");

        HttpSession session = request.getSession(false);
        String employeeCode = session == null ? null : (String) session.getAttribute("empCode");
        if (employeeCode == null || employeeCode.isBlank()) {
            denyAuthentication(request, response, path);
            return;
        }

        Set<PortalRole> roles;
        Principal principal;
        boolean mustChange;
        try (java.sql.Connection connection = databaseConfig.openConnection()) {
            roles = RoleRepository.findRoles(connection, employeeCode);
            principal = roles.isEmpty() ? null : Principal.load(connection, employeeCode, roles);
            mustChange = !roles.isEmpty() && mustChangePassword(connection, employeeCode);
        } catch (SQLException exception) {
            throw new ServletException("Unable to verify portal authorization.", exception);
        }
        if (roles.isEmpty()) {
            session.invalidate();
            denyAuthorization(request, response, path, "Your account has no assigned portal role. Contact a User Admin.");
            return;
        }
        if (mustChange && !path.equals("/change-password.jsp") && !path.equals("/api/account/password") && !path.equals("/logout") && !path.equals("/logout.jsp")) {
            if (path.startsWith("/api/")) {
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"error\":\"You must set a new password before continuing.\",\"passwordChangeRequired\":true}");
            } else {
                response.sendRedirect(request.getContextPath() + "/change-password.jsp");
            }
            return;
        }
        if (path.startsWith("/api/") && !"GET".equals(request.getMethod()) && !"HEAD".equals(request.getMethod())
                && !"1".equals(request.getHeader(CSRF_HEADER))) {
            denyAuthorization(request, response, path, "Request verification failed.");
            return;
        }
        if (path.startsWith("/admin/") && !roles.contains(PortalRole.USER_ADMIN)) {
            denyAuthorization(request, response, path, "User Admin access is required for this page.");
            return;
        }
        if (path.equals("/dbtest") && !roles.contains(PortalRole.USER_ADMIN)) {
            denyAuthorization(request, response, path, "User Admin access is required for database diagnostics.");
            return;
        }
        request.setAttribute(EMPLOYEE_CODE_ATTRIBUTE, employeeCode);
        request.setAttribute(ROLES_ATTRIBUTE, roles);
        request.setAttribute(Principal.ATTRIBUTE, principal);
        chain.doFilter(request, response);
    }

    /** True while the newest live user row for this code still carries the first-login lock; false when the column is not installed yet. */
    private static boolean mustChangePassword(java.sql.Connection connection, String employeeCode) throws SQLException {
        try (java.sql.PreparedStatement s = connection.prepareStatement("SELECT must_change_password FROM user WHERE emp_code = ? AND is_deleted = 0 ORDER BY user_pk_id DESC LIMIT 1")) {
            s.setString(1, employeeCode);
            try (java.sql.ResultSet rs = s.executeQuery()) { return rs.next() && rs.getInt(1) == 1; }
        } catch (SQLException e) {
            if ("42S22".equals(e.getSQLState())) return false;
            throw e;
        }
    }

    private boolean isPublic(String path) {
        return path.equals("/login.jsp") || path.equals("/login") || path.equals("/accessDenied.jsp")
                || path.startsWith("/images/") || path.startsWith("/assets/")
                || path.startsWith("/service/") || path.startsWith("/auth/");   // mobile API (no session by design) and SSO endpoints
    }

    private void denyAuthentication(HttpServletRequest request, HttpServletResponse response, String path) throws IOException {
        if (path.startsWith("/api/")) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"error\":\"Your session has expired. Please sign in again.\"}");
        } else {
            response.sendRedirect(request.getContextPath() + "/login.jsp");
        }
    }

    private void denyAuthorization(HttpServletRequest request, HttpServletResponse response, String path, String message)
            throws IOException, ServletException {
        if (path.startsWith("/api/")) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"error\":\"" + message.replace("\"", "'") + "\"}");
        } else {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            request.setAttribute("accessDeniedMessage", message);
            request.getRequestDispatcher("/accessDenied.jsp").forward(request, response);
        }
    }

    @Override
    public void destroy() { }
}
