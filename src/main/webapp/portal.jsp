<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8" %>
<%@ page import="java.util.*, com.jindal.portal.security.Principal, com.jindal.portal.security.PortalRole" %>
<%!
    /** HTML-escape helper for server-rendered values. */
    static String h(Object value) {
        if (value == null) return "";
        return String.valueOf(value).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
    /** JSON string escape safe inside a script element. */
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
    Principal me = (Principal) request.getAttribute(Principal.ATTRIBUTE);
    if (me == null) { response.sendRedirect(request.getContextPath() + "/login.jsp"); return; }
    boolean admin = me.isAdmin(), hod = me.isHod(), helpdesk = me.isHelpdesk(), employee = me.isEmployee();
    boolean hodRoleWithoutEmail = me.has(PortalRole.HOD_APPROVER) && !hod;

    // key -> {title, icon, section, subtitle}; only pages this principal may open are registered.
    Map<String, String[]> pages = new LinkedHashMap<>();
    pages.put("dashboard", new String[]{"Dashboard", "fa-table-cells-large", "Features", "Live figures for your role."});
    if (admin || hod || employee) pages.put("accommodation", new String[]{"Accommodation Requests", "fa-house-user", "Features", admin ? "Review accommodation requests from every department." : hod ? "Review requests from employees who report to you." : "Raise and track your accommodation requests."});
    if (admin || employee) pages.put("allotment", new String[]{"Accommodation Allotment", "fa-key", "Features", admin ? "Allotment register with flat, tower and booking details." : "Your allotment history."});
    if (admin) pages.put("allot", new String[]{"Allotment Screen", "fa-door-open", "Features", "Click Allot flat to choose the quarter for an approved request, or vacate an allotted quarter below."});
    if (admin) pages.put("flats", new String[]{"Manage Accommodation", "fa-building", "Features", "Colony inventory with occupancy, rent and assets per quarter."});
    if (admin || hod) pages.put("users", new String[]{"Manage User", "fa-users", "Features", admin ? "Employee directory, email maintenance and portal roles." : "Employees who list you as their HOD."});
    if (admin || helpdesk) pages.put("engineers", new String[]{"Manage Engineer", "fa-user-gear", "Features", "Maintenance engineers available for complaint assignment."});
    if (!admin) pages.put("helpdesk", new String[]{"Helpdesk", "fa-headset", "Management", "Look up an employee, request ID or quarter."});
    if (admin || helpdesk || hod || employee) pages.put("complaints", new String[]{"Complaints", "fa-clipboard-list", "Management", employee && !admin && !helpdesk ? "Raise accommodation complaints and follow their progress." : "Complaint register with category, quarter and engineer details."});
    if (admin || helpdesk) pages.put("maintenance", new String[]{"Maintenance / Service", "fa-screwdriver-wrench", "Management", "Assign engineers, update progress and close service requests."});
    if (admin || hod || employee) pages.put("shift", new String[]{"Shifting Requests", "fa-right-left", "Management", admin ? "Final review of HOD-approved shifting requests." : hod ? "Review shifting requests from your team." : "Request a change of quarter and track it."});
    pages.put("news", new String[]{"News / Notices", "fa-bullhorn", "Management", admin ? "Publish and maintain colony notices." : "Colony notices and announcements."});
    if (admin || helpdesk) pages.put("reports", new String[]{"Manage Reports", "fa-chart-column", "Management", "Live summaries and CSV exports."});
    if (admin) pages.put("masters", new String[]{"Master Lists", "fa-list-check", "Management", "Departments, designations, companies and locations used in the user forms."});
    if (admin) pages.put("quarteraccess", new String[]{"Quarter Access", "fa-user-lock", "Management", "Employees who may open the quarter section (request, shifting, complaints)."});
    if (admin || helpdesk) pages.put("assets", new String[]{"Asset Details", "fa-boxes-stacked", "Management", "Asset catalogue with category and installed quantities."});
    pages.put("profile", new String[]{"My Profile", "fa-id-badge", "Account", "Your employee record and current allotment."});

    String pageKey = request.getParameter("page");
    if ("requests".equals(pageKey)) pageKey = "accommodation"; // legacy URL
    boolean denied = pageKey != null && !pages.containsKey(pageKey) && Arrays.asList("accommodation","allotment","allot","flats","users","engineers","complaints","maintenance","shift","reports","assets","masters","quarteraccess").contains(pageKey);
    if (pageKey == null || !pages.containsKey(pageKey)) pageKey = "dashboard";
    if (denied) response.setStatus(403);
    // Employees and HODs use the top-band layout (colony.jsp); Super Admin and Helpdesk keep this sidebar shell.
    if (!admin && !me.has(PortalRole.HELPDESK) && (employee || me.has(PortalRole.HOD_APPROVER))) {
        String raw = request.getParameter("page");
        request.setAttribute("cpPage", "queue".equals(raw) || "decided".equals(raw) || "home".equals(raw) ? raw : pageKey);
        request.setAttribute("cpDenied", denied);
        request.getRequestDispatcher("/colony.jsp").forward(request, response);
        return;
    }
    String[] info = pages.get(pageKey);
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
<title><%= h(info[0]) %> · Jindal Colony Portal</title>
<link rel="icon" href="<%= ctx %>/images/jindal_logo_crop.png">
<link rel="stylesheet" href="<%= ctx %>/assets/vendor/fontawesome/css/all.min.css">
<link rel="stylesheet" href="<%= ctx %>/assets/css/portal.css?v=20261211a">
</head>
<body>
<aside class="sidebar" id="sidebar" aria-label="Main navigation">
  <div class="sidebar-brand"><img src="<%= ctx %>/assets/img/jindal-steel-logo-transparent.png?v=20261127" alt="Jindal Steel"></div>
  <a class="sidebar-profile" href="<%= ctx %>/portal.jsp?page=profile" title="My Profile" aria-label="Open my profile">
    <div class="avatar" aria-hidden="true"><%= h(initials) %></div>
    <div class="profile-info">
      <div class="profile-name" title="<%= h(me.displayName()) %>"><%= h(me.displayName()) %></div>
      <div class="profile-role"><%= h(me.primaryRoleLabel()) %> · <%= h(me.employeeCode()) %></div>
    </div>
  </a>
  <nav class="sidebar-nav">
<%  String section = null;
    for (Map.Entry<String, String[]> e : pages.entrySet()) {
        if (e.getKey().equals("profile")) continue;   // opened from the avatar at the top of the sidebar instead
        String[] v = e.getValue();
        if (!v[2].equals(section)) { section = v[2]; %>
    <div class="sidebar-label"><%= h(section) %></div>
<%      } %>
    <a href="<%= ctx %>/portal.jsp?page=<%= e.getKey() %>" class="nav-item <%= e.getKey().equals(pageKey) ? "active" : "" %>" <%= e.getKey().equals(pageKey) ? "aria-current=\"page\"" : "" %> title="<%= h(v[0]) %>"><i class="fas <%= v[1] %>" aria-hidden="true"></i><span><%= h(v[0]) %></span><b class="badge" data-badge="<%= e.getKey() %>" hidden></b></a>
<%  } %>
  </nav>
  <script>
  (function () {   // keep the menu where it was between pages, and make sure the open page's item is visible without scrolling
    var n = document.querySelector('.sidebar-nav'); if (!n) return;
    try { var s = sessionStorage.getItem('navScroll'); if (s !== null) n.scrollTop = +s; } catch (e) { }
    var a = n.querySelector('.nav-item.active');
    if (a) { var r = a.getBoundingClientRect(), b = n.getBoundingClientRect(); if (r.bottom > b.bottom) n.scrollTop += r.bottom - b.bottom + 8; else if (r.top < b.top) n.scrollTop -= b.top - r.top + 8; }
    n.addEventListener('scroll', function () { try { sessionStorage.setItem('navScroll', n.scrollTop); } catch (e) { } });
  })();
  </script>
  <div class="sidebar-logout"><a class="btn-logout" href="<%= ctx %>/logout"><i class="fas fa-power-off" aria-hidden="true"></i><span>Log Out</span></a></div>
</aside>
<div class="backdrop" id="backdrop"></div>
<div class="main-wrap" id="mainWrap">
  <header class="topbar">
    <button class="toggle-btn" id="sidebarToggle" type="button" aria-label="Toggle navigation" aria-controls="sidebar"><i class="fas fa-bars"></i></button>
    <form class="search-bar" role="search" action="<%= ctx %>/portal.jsp" method="get">
      <input type="hidden" name="page" value="helpdesk">
      <span class="search-label">Employee / Request / Quarter</span>
      <label class="sr-only" for="globalSearch">Search</label>
      <input type="search" id="globalSearch" name="q" placeholder="Search…" minlength="2" maxlength="80" value="<%= "helpdesk".equals(pageKey) ? h(request.getParameter("q")) : "" %>">
      <button type="submit" aria-label="Search"><i class="fas fa-magnifying-glass"></i></button>
    </form>
    <div class="topbar-right">
      <span class="topbar-date" id="topbarDate"></span>
      <div class="topbar-user"><div class="who"><strong><%= h(me.displayName()) %></strong><%= h(me.primaryRoleLabel()) %></div></div>
    </div>
  </header>
  <main class="page-content" id="content">
    <div id="newsTicker"></div><%-- News Updates ticker: filled by pages.js, shown on every page --%>
    <div class="page-head">
      <div>
        <div class="breadcrumb"><a href="<%= ctx %>/portal.jsp?page=dashboard">Workspace</a> / <%= h(info[0]) %></div>
        <h1 class="page-title"><%= "dashboard".equals(pageKey) ? h(admin ? "Super Admin Dashboard" : helpdesk ? "Helpdesk Dashboard" : hod ? "HOD Dashboard" : "My Dashboard") : h(info[0]) %></h1>
        <p class="page-sub"><%= h(info[3]) %></p>
      </div>
      <div class="page-actions" id="pageActions"></div>
    </div>
<%  if (denied) { %>
    <div class="callout callout-error"><i class="fas fa-lock"></i><div>Your role does not have access to that module. You have been returned to your dashboard.</div></div>
<%  } %>
<%  if (hodRoleWithoutEmail) { %>
    <div class="callout callout-warn"><i class="fas fa-triangle-exclamation"></i><div>You hold the HOD Approver role, but your employee profile has no login id. HOD queues are matched by the HOD's login id (as in the original portal), so ask a Super Admin to check your user record.</div></div>
<%  } %>
    <div id="app" data-page="<%= h(pageKey) %>"><div class="panel"><div class="empty-state"><i class="fas fa-spinner fa-spin"></i>Loading…</div></div></div>
  </main>
</div>
<div class="toast-host" id="toasts" aria-live="polite"></div>
<script id="portal-config" type="application/json">{"ctx":"<%= j(ctx) %>","page":"<%= j(pageKey) %>","employeeCode":"<%= j(me.employeeCode()) %>","name":"<%= j(me.displayName()) %>","roles":"<%= roleNames %>","admin":<%= admin %>,"hod":<%= hod %>,"helpdesk":<%= helpdesk %>,"employee":<%= employee %>,"query":"<%= j(request.getParameter("q")) %>","status":"<%= j(request.getParameter("status") == null ? "" : request.getParameter("status").replaceAll("[^0-9,]", "")) %>","open":"<%= j(request.getParameter("open") == null ? "" : request.getParameter("open").replaceAll("[^0-9]", "")) %>","action":"<%= j(request.getParameter("new") != null ? "new" : "") %>"}</script>
<script src="<%= ctx %>/assets/js/core.js?v=20261112d"></script>
<script src="<%= ctx %>/assets/js/pages.js?v=20261211f"></script>
</body>
</html>
