package com.jindal.portal.servlet;

import com.jindal.portal.filter.AuthorizationFilter;
import com.jindal.portal.security.DatabaseConfig;
import com.jindal.portal.security.PortalRole;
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

@WebServlet(name = "EngineerServlet", urlPatterns = "/api/engineers/*")
public class EngineerServlet extends HttpServlet {
    private transient DatabaseConfig databaseConfig;

    @Override
    public void init() throws ServletException {
        databaseConfig = DatabaseConfig.load(getClass().getClassLoader());
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setContentType("application/json;charset=UTF-8");
        if (!auth(request, response)) return;
        String path = request.getPathInfo();
        try (Connection c = databaseConfig.openConnection()) {
            if (path != null && path.startsWith("/")) {
                String id = path.substring(1);
                if (!id.isEmpty()) { detail(c, response, id); return; }
            }
            list(c, request, response);
        } catch (SQLException e) {
            response.setStatus(503);
            response.getWriter().write("{\"error\":\"Engineer data unavailable.\"}");
        }
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setContentType("application/json;charset=UTF-8");
        if (!auth(request, response)) return;
        Set<PortalRole> roles = roles(request);
        if (!roles.contains(PortalRole.USER_ADMIN)) { response.setStatus(403); response.getWriter().write("{\"error\":\"Admin required.\"}"); return; }
        String action = request.getParameter("action");
        try (Connection c = databaseConfig.openConnection()) {
            if ("add".equals(action)) add(c, request, response);
            else if ("edit".equals(action)) edit(c, request, response);
            else if ("deactivate".equals(action)) deactivate(c, request, response);
            else { response.setStatus(400); response.getWriter().write("{\"error\":\"Unknown action.\"}"); }
        } catch (SQLException e) {
            response.setStatus(503);
            response.getWriter().write("{\"error\":\"Operation failed.\"}");
        }
    }

    private boolean auth(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String ec = (String) request.getAttribute(AuthorizationFilter.EMPLOYEE_CODE_ATTRIBUTE);
        Set<PortalRole> r = roles(request);
        if (ec == null || r == null) { response.setStatus(401); response.getWriter().write("{\"error\":\"Authentication required.\"}"); return false; }
        return true;
    }

    @SuppressWarnings("unchecked")
    private Set<PortalRole> roles(HttpServletRequest request) {
        return (Set<PortalRole>) request.getAttribute(AuthorizationFilter.ROLES_ATTRIBUTE);
    }

    private void list(Connection c, HttpServletRequest request, HttpServletResponse response) throws SQLException, IOException {
        StringBuilder sb = new StringBuilder("{\"canManage\":")
                .append(roles(request).contains(PortalRole.USER_ADMIN)).append(",\"rows\":[");
        boolean first = true;
        try (PreparedStatement ps = c.prepareStatement("SELECT engineer_pk_id, engineer_name, engineer_dept, engineer_desg, engineer_loc, engineer_email, engineer_contact, engineer_comp FROM engineer WHERE COALESCE(is_Deleted,0)=0 ORDER BY engineer_pk_id DESC LIMIT 100");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (!first) sb.append(",");
                first = false;
                sb.append("{\"engineerId\":\"").append(esc(rs.getString("engineer_pk_id"))).append("\",")
                  .append("\"name\":\"").append(esc(rs.getString("engineer_name"))).append("\",")
                  .append("\"department\":\"").append(esc(rs.getString("engineer_dept"))).append("\",")
                  .append("\"designation\":\"").append(esc(rs.getString("engineer_desg"))).append("\",")
                  .append("\"location\":\"").append(esc(rs.getString("engineer_loc"))).append("\",")
                  .append("\"email\":\"").append(esc(rs.getString("engineer_email"))).append("\",")
                  .append("\"contact\":\"").append(esc(rs.getString("engineer_contact"))).append("\",")
                  .append("\"company\":\"").append(esc(rs.getString("engineer_comp"))).append("\"}");
            }
        }
        sb.append("]}");
        response.getWriter().write(sb.toString());
    }

    private void detail(Connection c, HttpServletResponse response, String id) throws SQLException, IOException {
        try (PreparedStatement ps = c.prepareStatement("SELECT engineer_pk_id, engineer_name, engineer_dept, engineer_desg, engineer_loc, engineer_email, engineer_contact, engineer_comp FROM engineer WHERE engineer_pk_id=? AND COALESCE(is_Deleted,0)=0")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    response.getWriter().write("{\"engineerId\":\"" + esc(rs.getString("engineer_pk_id")) + "\",\"name\":\"" + esc(rs.getString("engineer_name")) + "\",\"department\":\"" + esc(rs.getString("engineer_dept")) + "\",\"designation\":\"" + esc(rs.getString("engineer_desg")) + "\",\"location\":\"" + esc(rs.getString("engineer_loc")) + "\",\"email\":\"" + esc(rs.getString("engineer_email")) + "\",\"contact\":\"" + esc(rs.getString("engineer_contact")) + "\",\"company\":\"" + esc(rs.getString("engineer_comp")) + "\"}");
                } else {
                    response.setStatus(404);
                    response.getWriter().write("{\"error\":\"Not found.\"}");
                }
            }
        }
    }

    private void add(Connection c, HttpServletRequest req, HttpServletResponse res) throws SQLException, IOException {
        EngineerInput input = validateInput(req, res);
        if (input == null) return;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO engineer (engineer_name, engineer_dept, engineer_desg, engineer_loc, engineer_email, engineer_contact, engineer_comp, is_Deleted) VALUES (?,?,?,?,?,?,?,0)")) {
            bindInput(ps, input);
            ps.executeUpdate();
        }
        res.getWriter().write("{\"success\":true}");
    }

    private void edit(Connection c, HttpServletRequest req, HttpServletResponse res) throws SQLException, IOException {
        String id = req.getParameter("id");
        if (!validId(id)) { badRequest(res, "A valid engineer ID is required."); return; }
        EngineerInput input = validateInput(req, res);
        if (input == null) return;
        try (PreparedStatement ps = c.prepareStatement("UPDATE engineer SET engineer_name=?, engineer_dept=?, engineer_desg=?, engineer_loc=?, engineer_email=?, engineer_contact=?, engineer_comp=? WHERE engineer_pk_id=? AND COALESCE(is_Deleted,0)=0")) {
            bindInput(ps, input);
            ps.setString(8, id);
            int n = ps.executeUpdate();
            if (n == 0) { res.setStatus(404); res.getWriter().write("{\"error\":\"Not found.\"}"); return; }
        }
        res.getWriter().write("{\"success\":true}");
    }

    private void deactivate(Connection c, HttpServletRequest req, HttpServletResponse res) throws SQLException, IOException {
        String id = req.getParameter("id");
        if (!validId(id)) { badRequest(res, "A valid engineer ID is required."); return; }
        try (PreparedStatement ps = c.prepareStatement("UPDATE engineer SET is_Deleted=1 WHERE engineer_pk_id=? AND COALESCE(is_Deleted,0)=0")) {
            ps.setString(1, id);
            int n = ps.executeUpdate();
            if (n == 0) { res.setStatus(404); res.getWriter().write("{\"error\":\"Not found.\"}"); return; }
        }
        res.getWriter().write("{\"success\":true}");
    }

    /** Column sizes from the live schema: engineer_contact varchar(45), all other text columns varchar(255). */
    private EngineerInput validateInput(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String[][] limits = {{"name", "Name", "255"}, {"department", "Department", "255"}, {"designation", "Designation", "255"},
                {"location", "Location", "255"}, {"email", "Email", "255"}, {"contact", "Contact number", "45"}, {"company", "Company", "255"}};
        for (String[] limit : limits) {
            String value = req.getParameter(limit[0]);
            if (value != null && value.trim().length() > Integer.parseInt(limit[2])) {
                badRequest(res, limit[1] + " must be " + limit[2] + " characters or fewer."); return null;
            }
        }
        String name = field(req, "name");
        if (name == null) { badRequest(res, "Name is required."); return null; }
        String email = field(req, "email");
        if (email != null && !email.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")) {
            badRequest(res, "Enter a valid email address."); return null;
        }
        String contact = field(req, "contact");
        if (contact != null && !contact.matches("[0-9+\\-/ ,]{3,45}")) {
            badRequest(res, "Enter a valid contact number."); return null;
        }
        return new EngineerInput(name, field(req, "department"), field(req, "designation"),
                field(req, "location"), email, contact, field(req, "company"));
    }

    private String field(HttpServletRequest req, String name) {
        String value = req.getParameter(name);
        if (value == null) return null;
        value = value.trim();
        return value.isEmpty() ? null : value;
    }

    private void bindInput(PreparedStatement ps, EngineerInput input) throws SQLException {
        ps.setString(1, input.name); ps.setString(2, input.department); ps.setString(3, input.designation);
        ps.setString(4, input.location); ps.setString(5, input.email); ps.setString(6, input.contact);
        ps.setString(7, input.company);
    }

    private boolean validId(String id) { return id != null && id.matches("^[1-9][0-9]{0,9}$"); }

    private void badRequest(HttpServletResponse res, String message) throws IOException {
        res.setStatus(400); res.getWriter().write("{\"error\":\"" + esc(message) + "\"}");
    }

    private static final class EngineerInput {
        private final String name, department, designation, location, email, contact, company;
        private EngineerInput(String name, String department, String designation, String location,
                String email, String contact, String company) {
            this.name = name; this.department = department; this.designation = designation;
            this.location = location; this.email = email; this.contact = contact; this.company = company;
        }
    }

    private String esc(String v) {
        if (v == null) return "";
        return v.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n").replace("\r","\\r").replace("\t","\\t");
    }
}
