package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import java.io.IOException;
import java.util.Map;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.mindrot.jbcrypt.BCrypt;

/** POST /api/account/password: the signed-in user sets a new password (current password required) and the first-login lock is cleared. */
@WebServlet(name = "PasswordServlet", urlPatterns = {"/api/account/password"})
public class PasswordServlet extends ApiServlet {
    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            String cur = request.getParameter("currentPassword"), next = request.getParameter("newPassword"), again = request.getParameter("repeatPassword");
            if (cur == null || cur.isEmpty() || next == null || next.isEmpty()) throw fail(400, "Enter your current password and a new password.");
            if (!next.equals(again)) throw fail(400, "The new password and the repeated password do not match.");
            if (next.length() < 8 || next.length() > 72) throw fail(400, "The new password must be 8 to 72 characters.");
            if (!next.matches(".*[A-Za-z].*") || !next.matches(".*[0-9].*")) throw fail(400, "The new password must contain at least one letter and one digit.");
            if (next.equals(cur)) throw fail(400, "The new password must be different from the current one.");
            Map<String, Object> row = one(c, "SELECT user_pk_id AS id, password FROM user WHERE emp_code = ? AND is_deleted = 0 ORDER BY user_pk_id DESC LIMIT 1", p.employeeCode());
            if (row == null || !LoginServlet.matches(cur, (String) row.get("password"))) throw fail(400, "The current password is not correct.");
            update(c, "UPDATE user SET password = ?, must_change_password = 0, modify_date = NOW(), modify_by = ? WHERE user_pk_id = ?",
                    BCrypt.hashpw(next, BCrypt.gensalt(10)), p.employeeCode(), row.get("id"));
            return map("success", true);
        });
    }
}
