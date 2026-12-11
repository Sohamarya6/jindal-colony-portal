package com.jindal.portal.api;

import com.jindal.portal.security.DatabaseConfig;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Status e-mails for accommodation / shifting requests and complaints. Sending is asynchronous and can never fail or slow a
 * request: when no mail settings file exists the call returns immediately, and every error is logged, not thrown.
 * Settings (host, port, security, from, username, password) are read from an external properties file, in this order:
 * JVM property {@code portal.mail.config}, environment variable {@code PORTAL_MAIL_CONFIG}, {@code $CATALINA_BASE/conf/portal-mail.properties}.
 * Each attempt is also recorded in {@code notification_log} when that table exists.
 */
public final class Notifier {
    private Notifier() { }

    private static final Logger LOG = Logger.getLogger("com.jindal.portal.notify");
    /** One worker, at most 500 waiting mails; when the queue is full the newest mail is dropped and counted (see the warning in the log). */
    private static final AtomicLong DROPPED = new AtomicLong();
    private static final ExecutorService POOL = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(500),
            r -> { Thread t = new Thread(r, "portal-mail"); t.setDaemon(true); return t; },
            (r, ex) -> LOG.warning("Mail queue is full (500); newest mail dropped. Dropped so far: " + DROPPED.incrementAndGet()));
    private static volatile DatabaseConfig db;
    private static volatile Properties cached;
    private static volatile long cachedStamp = -1;

    static void use(DatabaseConfig config) { db = config; }

    private static Path file() {
        String p = System.getProperty("portal.mail.config");
        if (p == null || p.trim().isEmpty()) p = System.getenv("PORTAL_MAIL_CONFIG");
        if (p == null || p.trim().isEmpty()) { String base = System.getProperty("catalina.base"); if (base != null) p = base + "/conf/portal-mail.properties"; }
        return p == null ? null : Paths.get(p.trim());
    }

    /**
     * Mail settings, or null when mail is not configured. The file's last-modified time is checked on every call and the file is read
     * again only when it changed, so a new or edited settings file works without restarting Tomcat.
     */
    static Properties config() {
        try {
            Path f = file();
            if (f == null || !Files.isReadable(f)) { cached = null; cachedStamp = -1; return null; }
            long stamp = Files.getLastModifiedTime(f).toMillis();
            Properties c = cached;
            if (c != null && stamp == cachedStamp) return c;
            Properties p = new Properties();
            try (InputStream in = Files.newInputStream(f)) { p.load(in); }
            boolean ok = !p.getProperty("mail.host", "").trim().isEmpty() && p.getProperty("mail.from", "").matches(UserOps.EMAIL_RE) && !"false".equalsIgnoreCase(p.getProperty("mail.enabled"));
            cachedStamp = stamp;
            return cached = ok ? p : null;
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, "Mail settings could not be read; mail is skipped: " + e.getMessage());
            return null;
        }
    }

    private static String valid(Object email) {
        String e = email == null ? "" : String.valueOf(email).trim();
        return e.matches(UserOps.EMAIL_RE) && e.length() <= 255 ? e : null;
    }

    /**
     * Tells the employee (and the HOD when {@code alsoHod}) about {@code message}. {@code ref} is the request code, e.g. REQ12 or CMP34.
     * Never throws.
     */
    public static void notify(Connection c, String empCode, boolean alsoHod, String ref, String subject, String message) {
        try {
            Properties cfg = config();
            if (cfg == null) { LOG.fine("Mail not configured; skipped " + ref); return; }
            Map<String, Object> u = ApiServlet.one(c, "SELECT u.email AS email, u.hod_emailId AS hod, " + Scope.nameExpr("u") + " AS name FROM user u WHERE u.emp_code = ? AND u.is_deleted = 0 ORDER BY u.user_pk_id DESC LIMIT 1", empCode);
            if (u == null) return;
            Set<String> to = new LinkedHashSet<>();
            String own = valid(u.get("email"));
            if (own != null) to.add(own);
            if (alsoHod && u.get("hod") != null) {
                String h = valid(u.get("hod"));
                if (h == null) {
                    Map<String, Object> hu = ApiServlet.one(c, "SELECT email FROM user WHERE user_id = ? AND is_deleted = 0 ORDER BY user_pk_id DESC LIMIT 1", u.get("hod"));
                    h = hu == null ? null : valid(hu.get("email"));
                }
                if (h != null) to.add(h);
            }
            if (to.isEmpty()) { LOG.info("No e-mail address on record for " + empCode + "; skipped " + ref); return; }
            String body = "Dear " + (u.get("name") == null ? "Sir/Madam" : u.get("name")) + ",\n\n" + message + "\n\nReference: " + ref + "\nDate: "
                    + new SimpleDateFormat("dd/MM/yyyy HH:mm").format(new Date()) + "\n\nJindal Colony Portal (automated message, please do not reply)\n";
            for (String addr : to) POOL.execute(() -> deliver(cfg, empCode, addr, ref, subject, body));
        } catch (SQLException | RuntimeException e) {
            LOG.log(Level.WARNING, "Notification for " + ref + " was not queued: " + e);
        }
    }

    /** Package-private so the test can call it; never throws. */
    static void deliver(Properties cfg, String empCode, String to, String ref, String subject, String body) {
        String status = "sent", error = null;
        try { Mailer.send(cfg, Collections.singletonList(to), subject, body); }
        catch (IOException | RuntimeException e) { status = "failed"; error = String.valueOf(e.getMessage()); LOG.log(Level.WARNING, "Mail for " + ref + " to " + empCode + " failed: " + e); }
        DatabaseConfig d = db;
        if (d == null) return;
        try (Connection c = d.openConnection()) {
            ApiServlet.update(c, "INSERT INTO notification_log (emp_code, to_email, ref, subject, status, error) VALUES (?,?,?,?,?,?)", empCode, to, ref, subject,
                    status, error == null ? null : error.substring(0, Math.min(255, error.length())));
        } catch (SQLException e) { /* table is optional */ }
    }

    /** Mail history of a request for its detail page; empty when the log table does not exist. */
    public static List<Map<String, Object>> trail(Connection c, String ref) {
        try {
            return ApiServlet.rows(c, "SELECT created_at AS sentAt, subject, status FROM notification_log WHERE ref = ? ORDER BY id", ref);
        } catch (SQLException e) { return new ArrayList<>(); }
    }
}
