package com.jindal.portal.servlet;

import java.io.IOException;
import java.util.Enumeration;
import javax.servlet.ServletException;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;

/**
 * LogoutServlet handles session termination and user logout.
 * It invalidates the active HTTP session, clears authentication/session
 * attributes, deletes session cookies (including JSESSIONID), sets
 * anti-cache HTTP response headers, and redirects to the login page.
 */
@WebServlet(name = "LogoutServlet", urlPatterns = {"/logout", "/logout.jsp"})
public class LogoutServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        processLogout(request, response);
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        processLogout(request, response);
    }

    private void processLogout(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        // 1. Invalidate current HTTP session and remove all session attributes
        HttpSession session = request.getSession(false);
        if (session != null) {
            try {
                Enumeration<String> attributeNames = session.getAttributeNames();
                while (attributeNames != null && attributeNames.hasMoreElements()) {
                    session.removeAttribute(attributeNames.nextElement());
                }
            } catch (Exception ignored) {
            }
            session.invalidate();
        }

        // 2. Clear authentication / session cookies (including JSESSIONID)
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if ("JSESSIONID".equalsIgnoreCase(cookie.getName())) {
                    Cookie expiredCookie = new Cookie(cookie.getName(), "");
                    String contextPath = request.getContextPath();
                    expiredCookie.setPath(contextPath != null && !contextPath.isEmpty() ? contextPath : "/");
                    expiredCookie.setMaxAge(0);
                    expiredCookie.setHttpOnly(true);
                    response.addCookie(expiredCookie);
                }
            }
        }

        // 3. Set anti-cache headers so browser history/back button doesn't serve cached pages
        response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate"); // HTTP 1.1
        response.setHeader("Pragma", "no-cache"); // HTTP 1.0
        response.setDateHeader("Expires", 0); // Proxies

        // 4. Redirect to login page
        String contextPath = request.getContextPath();
        if (contextPath == null) {
            contextPath = "";
        }
        response.sendRedirect(contextPath + "/login.jsp");
    }
}
