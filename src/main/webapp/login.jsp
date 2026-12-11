<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8" %>
<%
    // Already signed in? Go straight to the portal.
    if (session != null && session.getAttribute("empCode") != null && request.getAttribute("errorMsg") == null) {
        response.sendRedirect(request.getContextPath() + "/portal.jsp?page=dashboard");
        return;
    }
    String ctx = request.getContextPath();
    Object err = request.getAttribute("errorMsg");
    String error = err == null ? null : String.valueOf(err).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    String typed = request.getParameter("empCode");
    String code = typed == null ? "" : typed.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
%>
<!doctype html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Sign in · Jindal Colony Management</title>
<link rel="icon" href="<%= ctx %>/images/jindal_logo_crop.png">
<link rel="stylesheet" href="<%= ctx %>/assets/vendor/fontawesome/css/all.min.css">
<link rel="stylesheet" href="<%= ctx %>/assets/css/portal.css?v=20261112d">
</head>
<body class="login-body">
<header class="login-top">
  <img src="<%= ctx %>/assets/img/jindal-steel-logo-transparent.png?v=20261127" alt="Jindal Steel logo">
  <span class="brand"><b>Colony</b> Management</span>
  <div class="helplines">
    <div><strong>Fire Help</strong><a class="help-fire" href="tel:9777443380"><i class="fas fa-phone"></i> 97-7744-3380</a></div>
    <div><strong>Health Centre</strong><a class="help-health" href="tel:9777643380"><i class="fas fa-phone"></i> 97-7764-3380</a></div>
  </div>
</header>
<main class="login-main">
  <div class="login-card">
    <section class="login-art" aria-hidden="true">
      <span class="welcome">WELCOME TO</span>
      <h1>Colony Management <span>Portal</span></h1>
      <p>Accommodation, maintenance and shifting requests for Jindal Steel colony residents.</p>
      <div class="pills"><span>Accommodation</span><span>Maintenance</span><span>Shifting</span></div>
    </section>
    <section class="login-form">
      <h2>User Login</h2>
      <p class="sub">Sign in with your employee code.</p>
      <% if (error != null) { %>
      <div class="callout callout-error" role="alert"><i class="fas fa-circle-exclamation"></i><div><%= error %></div></div>
      <% } %>
      <form id="loginForm" action="<%= ctx %>/login" method="post" novalidate>
        <div class="field">
          <label for="empCode">Employee code</label>
          <input class="input" type="text" id="empCode" name="empCode" value="<%= code %>" autocomplete="username" autocapitalize="off" spellcheck="false" maxlength="64" required autofocus placeholder="Enter your employee code">
        </div>
        <div class="field">
          <label for="password">Password</label>
          <div class="password-wrap">
            <input class="input" style="width:100%;padding-right:42px" type="password" id="password" name="password" autocomplete="current-password" maxlength="128" required placeholder="Enter your password">
            <button type="button" id="togglePw" aria-label="Show password"><i class="fas fa-eye"></i></button>
          </div>
        </div>
        <p class="form-error" id="clientError" role="alert"></p>
        <button class="btn btn-accent btn-signin" type="submit" id="signIn">Sign in</button>
      </form>
      <% if (com.jindal.portal.servlet.SamlServlet.isEnabled(application)) { %>
      <p class="login-help"><a class="btn btn-ghost" href="<%= ctx %>/auth/sso"><i class="fas fa-right-to-bracket"></i> Sign in with company SSO</a></p>
      <% } %>
      <p class="login-help">Forgot your password or locked out? Contact <a href="mailto:admin@jindalcc.com">admin@jindalcc.com</a></p>
    </section>
  </div>
</main>
<script>
(function () {
  var form = document.getElementById('loginForm'), pw = document.getElementById('password'), t = document.getElementById('togglePw');
  t.addEventListener('click', function () { var show = pw.type === 'password'; pw.type = show ? 'text' : 'password'; t.setAttribute('aria-label', show ? 'Hide password' : 'Show password'); t.innerHTML = '<i class="fas ' + (show ? 'fa-eye-slash' : 'fa-eye') + '"></i>'; });
  form.addEventListener('submit', function (e) {
    var code = document.getElementById('empCode').value.trim(), msg = '';
    if (!code && !pw.value) msg = 'Enter your employee code and password.';
    else if (!code) msg = 'Enter your employee code.';
    else if (!pw.value) msg = 'Enter your password.';
    if (msg) { e.preventDefault(); document.getElementById('clientError').textContent = msg; return; }
    var b = document.getElementById('signIn'); b.disabled = true; b.textContent = 'Signing in…';
  });
})();
</script>
</body>
</html>
