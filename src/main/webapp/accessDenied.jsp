<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8" %>
<%
    Object m = request.getAttribute("accessDeniedMessage");
    String message = m == null ? "You do not have permission to open this part of the portal." : String.valueOf(m);
    message = message.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    String ctx = request.getContextPath();
    boolean signedIn = session != null && session.getAttribute("empCode") != null;
%>
<!doctype html>
<html lang="en"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Access denied · Jindal Colony Portal</title>
<link rel="stylesheet" href="<%= ctx %>/assets/vendor/fontawesome/css/all.min.css"><link rel="stylesheet" href="<%= ctx %>/assets/css/portal.css?v=20261112d"></head>
<body><main class="message-page"><div class="message-card"><div class="icon"><i class="fas fa-lock"></i></div><h1>Access denied</h1><p><%= message %></p>
<a class="btn btn-primary" href="<%= ctx %>/<%= signedIn ? "portal.jsp?page=dashboard" : "login.jsp" %>"><%= signedIn ? "Back to dashboard" : "Return to sign in" %></a></div></main></body></html>
