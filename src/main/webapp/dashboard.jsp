<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8" %><%
    // Legacy URL. The old static dashboard (hard-coded sample rows) is retired; the live dashboard is portal.jsp.
    response.sendRedirect(request.getContextPath() + "/portal.jsp?page=dashboard");
%>
