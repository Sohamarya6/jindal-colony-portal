package com.jindal.portal.servlet;

import com.jindal.portal.security.DatabaseConfig;
import com.jindal.portal.security.LoginThrottle;
import com.jindal.portal.security.PortalRole;
import com.jindal.portal.security.RoleRepository;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Set;
import javax.servlet.ServletException;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import org.mindrot.jbcrypt.BCrypt;

/**
 * Authenticates an employee code + password against the {@code user} table.
 *
 * <p>{@code user.emp_code} is not unique (138 codes are duplicated), so the newest live row
 * ({@code is_deleted = 0}, highest {@code user_pk_id}) is used, exactly as {@code Principal} resolves the
 * signed-in user. Passwords must be stored as BCrypt; a stored value that is not BCrypt never matches
 * (legacy plain values were hashed by {@code tools/HashLegacyPasswords.java}). After 5 wrong passwords for
 * one code from one address, or 20 from one address, sign-in is refused for 15 minutes
 * ({@link LoginThrottle}). On success the session is regenerated (prevents session fixation) and only the
 * employee code is stored in it; roles are reloaded on every request by {@code AuthorizationFilter}.
 */
@WebServlet(name = "LoginServlet", urlPatterns = "/login")
public class LoginServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    private static final int MAX_CODE_LENGTH = 255;
    private static final int MAX_PASSWORD_LENGTH = 255;
    private static final LoginThrottle THROTTLE = new LoginThrottle(5, 20, 15 * 60 * 1000L, System::currentTimeMillis);

    private transient DatabaseConfig databaseConfig;

    @Override
    public void init() throws ServletException {
        databaseConfig = DatabaseConfig.load(getClass().getClassLoader());
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.sendRedirect(request.getContextPath() + "/login.jsp");
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        String empCode = request.getParameter("empCode");
        String password = request.getParameter("password");
        empCode = empCode == null ? "" : empCode.trim();

        if (empCode.isEmpty() || password == null || password.isEmpty()) {
            fail(request, response, "Employee Code and Password are required.");
            return;
        }
        if (empCode.length() > MAX_CODE_LENGTH || password.length() > MAX_PASSWORD_LENGTH) {
            fail(request, response, "Invalid credentials.");
            return;
        }
        String address = request.getRemoteAddr();
        long retryAfter = THROTTLE.retryAfterSeconds(address, empCode);
        if (retryAfter > 0) {
            response.setStatus(429);
            response.setHeader("Retry-After", String.valueOf(retryAfter));
            fail(request, response, "Too many failed sign-in attempts. Try again in " + ((retryAfter + 59) / 60) + " minute(s).");
            return;
        }

        try (Connection conn = databaseConfig.openConnection()) {
            String storedHash = null;
            boolean found = false;
            String sql = "SELECT password FROM user WHERE emp_code = ? AND is_deleted = 0 ORDER BY user_pk_id DESC LIMIT 1";
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setString(1, empCode);
                try (ResultSet rs = stmt.executeQuery()) {
                    if (rs.next()) {
                        found = true;
                        storedHash = rs.getString(1);
                    }
                }
            }
            if (!found || !matches(password, storedHash)) {
                THROTTLE.failed(address, empCode);
                fail(request, response, "Invalid credentials.");
                return;
            }
            THROTTLE.succeeded(address, empCode);
            Set<PortalRole> roles = RoleRepository.findRoles(conn, empCode);
            if (roles.isEmpty()) {
                boolean deactivated;
                try (PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM user WHERE emp_code = ? AND is_deleted = 0 AND user_status <> 0")) {
                    stmt.setString(1, empCode);
                    try (ResultSet rs = stmt.executeQuery()) { deactivated = rs.next() && rs.getInt(1) > 0; }
                }
                fail(request, response, deactivated ? "Your account is deactivated. Contact a User Admin."
                        : "Your account has no assigned portal role. Contact a User Admin.");
                return;
            }
            HttpSession previousSession = request.getSession(false);
            if (previousSession != null) {
                previousSession.invalidate();
            }
            HttpSession session = request.getSession(true);
            session.setAttribute("empCode", empCode);
            response.sendRedirect(request.getContextPath() + "/portal.jsp?page=dashboard");
        } catch (SQLException e) {
            getServletContext().log("LoginServlet: database error SQLState=" + e.getSQLState());
            fail(request, response, "The portal database is temporarily unavailable. Please try again.");
        }
    }

    /** BCrypt only: a stored value that is not a BCrypt hash never matches. Package-private for the test. */
    static boolean matches(String password, String stored) {
        if (stored == null || !(stored.startsWith("$2a$") || stored.startsWith("$2b$") || stored.startsWith("$2y$"))) return false;
        try {
            return BCrypt.checkpw(password, stored.startsWith("$2a$") ? stored : "$2a$" + stored.substring(4));
        } catch (RuntimeException malformed) { // jbcrypt throws IllegalArgument or StringIndexOutOfBounds on a bad hash
            return false;
        }
    }

    private static void fail(HttpServletRequest request, HttpServletResponse response, String message)
            throws ServletException, IOException {
        request.setAttribute("errorMsg", message);
        request.getRequestDispatcher("/login.jsp").forward(request, response);
    }
}
