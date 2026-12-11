package com.jindal.portal.servlet;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.mindrot.jbcrypt.BCrypt;

public class LoginServletTest {
    @Test
    public void bcryptHashesMatchOnlyTheRightPassword() {
        String hash = BCrypt.hashpw("Secret#1", BCrypt.gensalt(4));
        assertTrue(LoginServlet.matches("Secret#1", hash));
        assertFalse(LoginServlet.matches("secret#1", hash));
        assertTrue("$2y$ (PHP) hashes are accepted", LoginServlet.matches("Secret#1", "$2y$" + hash.substring(4)));
    }

    @Test
    public void plainTextStoredPasswordsNeverMatch() {
        assertFalse(LoginServlet.matches("abc123", "abc123"));
        assertFalse(LoginServlet.matches("", ""));
        assertFalse(LoginServlet.matches("x", null));
        assertFalse("malformed hash", LoginServlet.matches("x", "$2a$10$tooShort"));
    }
}
