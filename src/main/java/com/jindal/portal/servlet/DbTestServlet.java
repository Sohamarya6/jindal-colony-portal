package com.jindal.portal.servlet;

import com.jindal.portal.security.DatabaseConfig;
import java.io.IOException;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import javax.servlet.ServletException;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Super Admin diagnostic: verifies that the application can reach MySQL and reports the connected
 * schema name. No credentials or stack traces are returned to the browser.
 */
@WebServlet(name = "DbTestServlet", urlPatterns = "/dbtest")
public class DbTestServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    private transient DatabaseConfig databaseConfig;

    @Override
    public void init() throws ServletException {
        databaseConfig = DatabaseConfig.load(getClass().getClassLoader());
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        resp.setContentType("application/json;charset=UTF-8");
        resp.setHeader("Cache-Control", "no-store");
        try (Connection conn = databaseConfig.openConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT DATABASE() AS dbname");
                ResultSet rs = ps.executeQuery()) {
            PrintWriter out = resp.getWriter();
            if (rs.next()) {
                out.write("{\"database\":\"" + String.valueOf(rs.getString("dbname")).replaceAll("[^A-Za-z0-9_]", "") + "\"}");
            } else {
                resp.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
                out.write("{\"error\":\"Unable to determine database\"}");
            }
        } catch (SQLException e) {
            getServletContext().log("DbTestServlet: SQLState=" + e.getSQLState() + " ErrorCode=" + e.getErrorCode());
            resp.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            resp.getWriter().write("{\"error\":\"Database connection failed\"}");
        }
    }
}
