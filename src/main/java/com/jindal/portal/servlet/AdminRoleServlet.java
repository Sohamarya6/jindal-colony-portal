package com.jindal.portal.servlet;

import java.io.IOException;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Legacy role-assignment URL. Role assignment now lives in Manage User (Super Admin only) and is
 * served by the CSRF-protected {@code /api/users} endpoint; this path is kept so old bookmarks work.
 * The authorization filter already restricts /admin/* to ROLE_SUPERADMIN.
 */
@WebServlet("/admin/roles")
public class AdminRoleServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.sendRedirect(request.getContextPath() + "/portal.jsp?page=users");
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.sendRedirect(request.getContextPath() + "/portal.jsp?page=users");
    }
}
