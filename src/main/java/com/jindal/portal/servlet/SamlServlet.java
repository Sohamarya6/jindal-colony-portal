package com.jindal.portal.servlet;

import com.jindal.portal.security.DatabaseConfig;
import com.jindal.portal.security.PortalRole;
import com.jindal.portal.security.RoleRepository;
import com.jindal.portal.sso.SamlValidator;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import javax.servlet.ServletContext;
import javax.servlet.ServletException;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;

/**
 * Single sign-on (SAML 2.0, web browser SSO) against the company identity provider.
 *
 * <ul>
 *   <li>{@code GET /auth/sso} sends the browser to the identity provider with an AuthnRequest (redirect binding).</li>
 *   <li>{@code POST /auth/validateSAML.jisl} (the address the old portal used, so the provider's setting need not change)
 *       receives the signed response, verifies it ({@link SamlValidator}) and signs the matching employee in.</li>
 * </ul>
 * It is OFF until these settings exist (db.properties, or the override file the database settings come from):
 * {@code sso.idp.certFile} (PEM X.509 certificate of the identity provider), {@code sso.idp.loginUrl}; recommended:
 * {@code sso.idp.issuer}, {@code sso.sp.entityId} (audience), {@code sso.sp.acsUrl} (this portal's full /auth/validateSAML.jisl URL).
 * The user is found by login id (user.user_id, normally the e-mail), then e-mail, then employee code, and must already hold a portal role.
 */
@WebServlet(name = "SamlServlet", urlPatterns = {"/auth/sso", "/auth/validateSAML.jisl"})
public class SamlServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    private transient DatabaseConfig db;

    @Override
    public void init() throws ServletException { db = DatabaseConfig.load(getClass().getClassLoader()); }

    /** True when the identity provider settings are present (login.jsp shows the SSO button only then). */
    public static boolean isEnabled(ServletContext ctx) {
        try {
            DatabaseConfig c = DatabaseConfig.load(ctx.getClassLoader());
            return c.property("sso.idp.certFile") != null && c.property("sso.idp.loginUrl") != null;
        } catch (ServletException | RuntimeException e) { return false; }
    }

    private boolean configured() { return db.property("sso.idp.certFile") != null && db.property("sso.idp.loginUrl") != null; }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!configured()) { reject(request, response, "Single sign-on is not set up on this server."); return; }
        String acs = db.property("sso.sp.acsUrl") == null ? request.getRequestURL().toString().replace("/auth/sso", "/auth/validateSAML.jisl") : db.property("sso.sp.acsUrl");
        String entity = db.property("sso.sp.entityId") == null ? acs : db.property("sso.sp.entityId");
        String xml = "<samlp:AuthnRequest xmlns:samlp=\"urn:oasis:names:tc:SAML:2.0:protocol\" xmlns:saml=\"urn:oasis:names:tc:SAML:2.0:assertion\" ID=\"_" + UUID.randomUUID()
                + "\" Version=\"2.0\" IssueInstant=\"" + Instant.now() + "\" ProtocolBinding=\"urn:oasis:names:tc:SAML:2.0:bindings:HTTP-POST\" AssertionConsumerServiceURL=\"" + esc(acs) + "\">"
                + "<saml:Issuer>" + esc(entity) + "</saml:Issuer></samlp:AuthnRequest>";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (DeflaterOutputStream d = new DeflaterOutputStream(bo, new Deflater(Deflater.DEFLATED, true))) { d.write(xml.getBytes(StandardCharsets.UTF_8)); }
        String base = db.property("sso.idp.loginUrl");
        response.sendRedirect(base + (base.contains("?") ? "&" : "?") + "SAMLRequest=" + URLEncoder.encode(Base64.getEncoder().encodeToString(bo.toByteArray()), "UTF-8"));
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException, ServletException {
        if (!configured()) { reject(request, response, "Single sign-on is not set up on this server."); return; }
        String saml = request.getParameter("SAMLResponse");
        if (saml == null || saml.isEmpty() || saml.length() > 400_000) { reject(request, response, "Single sign-on failed."); return; }
        String nameId;
        try {
            X509Certificate cert;
            try (InputStream in = new FileInputStream(db.property("sso.idp.certFile"))) { cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in); }
            nameId = new SamlValidator(cert, db.property("sso.idp.issuer"), db.property("sso.sp.entityId"), db.property("sso.sp.acsUrl")).nameId(saml, Instant.now());
        } catch (SamlValidator.SamlException e) {
            getServletContext().log("SAML rejected: " + e.getMessage());
            reject(request, response, "Single sign-on failed: " + e.getMessage()); return;
        } catch (Exception e) {
            getServletContext().log("SAML error", e);
            reject(request, response, "Single sign-on failed."); return;
        }
        try (Connection c = db.openConnection()) {
            String emp = null;
            try (PreparedStatement ps = c.prepareStatement("SELECT emp_code FROM user WHERE is_deleted = 0 AND (LOWER(user_id) = LOWER(?) OR LOWER(email) = LOWER(?) OR emp_code = ?) ORDER BY (LOWER(user_id) = LOWER(?)) DESC, user_pk_id DESC LIMIT 1")) {
                for (int i = 1; i <= 4; i++) ps.setString(i, nameId);
                try (ResultSet rs = ps.executeQuery()) { if (rs.next()) emp = rs.getString(1); }
            }
            Set<PortalRole> roles = emp == null ? Set.of() : RoleRepository.findRoles(c, emp);
            if (emp == null || roles.isEmpty()) { reject(request, response, "Your account is not set up for this portal. Contact a User Admin."); return; }
            HttpSession old = request.getSession(false);
            if (old != null) old.invalidate();
            request.getSession(true).setAttribute("empCode", emp);
            response.sendRedirect(request.getContextPath() + "/portal.jsp?page=dashboard");
        } catch (SQLException e) {
            getServletContext().log("SamlServlet database error SQLState=" + e.getSQLState());
            reject(request, response, "The portal database is temporarily unavailable. Please try again.");
        }
    }

    private static String esc(String s) { return s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;"); }

    private static void reject(HttpServletRequest request, HttpServletResponse response, String message) throws IOException {
        try {
            request.setAttribute("errorMsg", message);
            request.getRequestDispatcher("/login.jsp").forward(request, response);
        } catch (ServletException e) { response.sendError(403, message); }
    }
}
