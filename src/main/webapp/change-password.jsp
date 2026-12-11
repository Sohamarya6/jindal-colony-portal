<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8" %>
<%
    String ctx = request.getContextPath();
%>
<!doctype html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Set a new password · Jindal Colony Management</title>
<link rel="icon" href="<%= ctx %>/images/jindal_logo_crop.png">
<link rel="stylesheet" href="<%= ctx %>/assets/vendor/fontawesome/css/all.min.css">
<link rel="stylesheet" href="<%= ctx %>/assets/css/portal.css?v=20261112d">
</head>
<body class="login-body">
<header class="login-top">
  <img src="<%= ctx %>/assets/img/jindal-steel-logo-transparent.png?v=20261127" alt="Jindal Steel logo">
  <span class="brand"><b>Colony</b> Management</span>
</header>
<main class="login-main">
  <div class="login-card" style="max-width:480px;margin:0 auto;display:block">
    <section class="login-form" style="width:auto">
      <h2>Set a new password</h2>
      <p class="sub">Your account is using a temporary password. Choose a new one to continue.</p>
      <form id="pwForm" novalidate>
        <div class="field">
          <label for="currentPassword">Current (temporary) password</label>
          <input class="input" type="password" id="currentPassword" name="currentPassword" autocomplete="current-password" maxlength="128" required autofocus>
        </div>
        <div class="field">
          <label for="newPassword">New password</label>
          <input class="input" type="password" id="newPassword" name="newPassword" autocomplete="new-password" maxlength="72" required>
          <span class="hint">8 to 72 characters, with at least one letter and one digit.</span>
        </div>
        <div class="field">
          <label for="repeatPassword">Repeat new password</label>
          <input class="input" type="password" id="repeatPassword" name="repeatPassword" autocomplete="new-password" maxlength="72" required>
        </div>
        <p class="form-error" id="err" role="alert"></p>
        <button class="btn btn-accent btn-signin" type="submit" id="save">Save and continue</button>
      </form>
      <p class="login-help"><a href="<%= ctx %>/logout">Sign out</a></p>
    </section>
  </div>
</main>
<script>
(function () {
  var form = document.getElementById('pwForm'), err = document.getElementById('err'), btn = document.getElementById('save');
  form.addEventListener('submit', function (e) {
    e.preventDefault(); err.textContent = '';
    var cur = form.currentPassword.value, nw = form.newPassword.value, rep = form.repeatPassword.value;
    if (!cur || !nw || !rep) { err.textContent = 'Fill in all three fields.'; return; }
    if (nw !== rep) { err.textContent = 'The new password and the repeated password do not match.'; return; }
    btn.disabled = true; btn.textContent = 'Saving…';
    var body = new URLSearchParams({ currentPassword: cur, newPassword: nw, repeatPassword: rep });
    fetch('<%= ctx %>/api/account/password', { method: 'POST', headers: { 'X-Portal-Request': '1', 'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded' }, body: body, credentials: 'same-origin' })
      .then(function (r) { return r.json().catch(function () { return {}; }).then(function (j) { return { ok: r.ok, j: j }; }); })
      .then(function (x) {
        if (x.ok) { window.location.href = '<%= ctx %>/portal.jsp?page=dashboard'; return; }
        err.textContent = x.j.error || 'The password could not be changed.'; btn.disabled = false; btn.textContent = 'Save and continue';
      })
      .catch(function () { err.textContent = 'The server could not be reached. Try again.'; btn.disabled = false; btn.textContent = 'Save and continue'; });
  });
})();
</script>
</body>
</html>
