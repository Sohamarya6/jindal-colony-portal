<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8" %>
<%@ page import="java.util.*, com.jindal.portal.security.Principal, com.jindal.portal.security.PortalRole" %>
<%!
    static String h(Object value) {
        if (value == null) return "";
        return String.valueOf(value).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
    static String j(Object value) {
        if (value == null) return "";
        StringBuilder sb = new StringBuilder();
        for (char c : String.valueOf(value).toCharArray()) {
            if (c == '"' || c == '\\' || c == '<' || c == '>' || c == '&' || c < 0x20) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.toString();
    }
%>
<%
    /* Employee and HOD pages (top-band layout). Reached through portal.jsp, which keeps the old URLs working. */
    Principal me = (Principal) request.getAttribute(Principal.ATTRIBUTE);
    if (me == null) { response.sendRedirect(request.getContextPath() + "/login.jsp"); return; }
    if (me.isAdmin() || me.has(PortalRole.HELPDESK)) { response.sendRedirect(request.getContextPath() + "/portal.jsp"); return; }
    boolean hod = me.isHod();
    String cpKey = (String) request.getAttribute("cpPage");
    if (cpKey == null) cpKey = request.getParameter("page");
    if (cpKey == null) cpKey = "home";
    if (("queue".equals(cpKey) || "decided".equals(cpKey)) && !hod) { response.setStatus(403); request.setAttribute("cpDenied", Boolean.TRUE); cpKey = "home"; }
    // Old register URLs map onto the new screens.
    if ("dashboard".equals(cpKey)) cpKey = "home";
    if ("accommodation".equals(cpKey) || "allotment".equals(cpKey) || "complaints".equals(cpKey) || "shift".equals(cpKey)) cpKey = "requests";
    if (!Arrays.asList("home", "requests", "news", "profile", "queue", "decided").contains(cpKey)) cpKey = "home";
    boolean denied = Boolean.TRUE.equals(request.getAttribute("cpDenied"));
    // The brand logo (PNG supplied by the brand team) lives in assets/img; it is shown only when the file is present.
    boolean hasLogo = application.getResource("/assets/img/jindal-steel-logo-transparent.png") != null;
    String ctx = request.getContextPath();
    String initials = me.displayName().trim().isEmpty() ? "U" : me.displayName().trim().substring(0, 1).toUpperCase();
    StringBuilder roleNames = new StringBuilder();
    for (PortalRole r : me.roles()) { if (roleNames.length() > 0) roleNames.append(','); roleNames.append(r.name()); }
%>
<!doctype html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Colony Portal Â· Jindal Steel</title>
<link rel="icon" href="<%= ctx %>/images/jindal_logo_crop.png">
<link rel="stylesheet" href="<%= ctx %>/assets/vendor/fontawesome/css/all.min.css">
<link rel="stylesheet" href="<%= ctx %>/assets/css/portal.css?v=20261211a">
<link rel="stylesheet" href="<%= ctx %>/assets/css/colony.css?v=20261211a">
<link rel="stylesheet" href="<%= ctx %>/assets/css/refs/ref-a.css?v=20261127f"><%-- chosen design: side rail (1111 px and wider) --%>
</head>
<body class="cp" data-layout="band">
<a class="cp-skip" href="#cpMain">Skip to content</a>
<header class="cp-band">
  <div class="cp-nav">
    <div class="cp-logo">
<%  if (hasLogo) { %>
      <span class="cp-logo-card"><img src="<%= ctx %>/assets/img/jindal-steel-logo-light.png?v=20261210" alt="Jindal Steel logo"></span>
      <span class="cp-logo-text">Colony Portal</span>
<%  } else { /* the supplied logo file is not in assets/img yet: keep the text mark so no image 404s */ %>
      <div class="cp-mark" aria-hidden="true">JS</div><div>Jindal Steel<small>Colony Portal</small></div>
<%  } %>
    </div>
    <button class="cp-burger" id="cpBurger" type="button" aria-expanded="false" aria-controls="cpMenu" aria-label="Open menu"><svg width="24" height="24" viewBox="0 0 24 24" aria-hidden="true"><path d="M4 7h16M4 12h16M4 17h16"/></svg></button>
    <nav class="cp-menu" id="cpMenu" aria-label="Main"></nav>
    <div class="cp-who">
      <button type="button" class="cp-who-link" data-page="profile" title="My Profile" aria-label="Open my profile">
      <div class="cp-avatar" data-avatar aria-hidden="true"><%= h(initials) %></div>
      <div class="cp-who-text"><b><%= h(me.displayName()) %></b><small><%= h(me.designation() != null ? me.designation() : me.primaryRoleLabel()) %></small></div>
      </button>
      <a class="cp-logout" href="<%= ctx %>/logout">Log out</a>
    </div>
  </div>
  <div class="cp-hero">
    <div><h1 id="cpHeroH">Hello, <%= h(me.displayName().split(" ")[0]) %></h1><p id="cpHeroP">&nbsp;</p></div>
    <div class="cp-ticket" id="cpTicket" aria-live="polite"></div>
  </div>
</header>
<main class="cp-wrap" id="cpMain" tabindex="-1">
<%  if (denied) { %>
  <div class="cp-say cp-say-no" role="alert"><span>Your role does not have access to that page. You have been returned to your home.</span></div>
<%  } %>
  <div id="cpScreen"><div class="cp-card cp-empty">Loadingâ€¦</div></div>
</main>
<div class="toast-host" id="toasts" aria-live="polite"></div>
<script id="portal-config" type="application/json">{"ctx":"<%= j(ctx) %>","page":"<%= j(cpKey) %>","employeeCode":"<%= j(me.employeeCode()) %>","name":"<%= j(me.displayName()) %>","roles":"<%= roleNames %>","admin":false,"hod":<%= hod %>,"helpdesk":false,"employee":<%= me.isEmployee() %>,"query":"","status":"","open":"","action":""}</script>
<script src="<%= ctx %>/assets/js/core.js?v=20261112d"></script>
<script src="<%= ctx %>/assets/js/pages.js?v=20261211f"></script>
<script src="<%= ctx %>/assets/js/colony.js?v=20261211a"></script>
</body>
</html>
