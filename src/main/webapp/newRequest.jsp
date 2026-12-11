<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8" %><%
    // Legacy URL. The accommodation request form now opens inside the portal and posts to /api/accommodation-requests.
    response.sendRedirect(request.getContextPath() + "/portal.jsp?page=accommodation&new=1");
%>
