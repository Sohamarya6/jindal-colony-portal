package com.jindal.portal.api;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.Test;

/**
 * Tests the SMTP sender against a tiny fake server on a free localhost port. The fake server uses made-up login values, never real ones.
 * The TLS host-name check cannot be run here (it needs a real certificate), so these tests use security=none, which exists for this purpose.
 */
public class MailerTest {

    /** Fake SMTP server: handles one connection. {@code rcptReply} is what it answers to RCPT TO. */
    private static final class Fake implements Runnable, AutoCloseable {
        final ServerSocket ss; final String rcptReply;
        final List<String> got = new ArrayList<>(); volatile String subject = "", body = "", rcpt = "";
        Fake(String rcptReply) throws IOException { this.rcptReply = rcptReply; ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress()); }
        int port() { return ss.getLocalPort(); }
        @Override public void run() {
            try (Socket s = ss.accept()) {
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                OutputStream out = s.getOutputStream();
                say(out, "220 fake ready");
                String line; boolean data = false, hdr = true; StringBuilder b = new StringBuilder();
                while ((line = in.readLine()) != null) {
                    got.add(line);
                    if (data) {
                        if (line.equals(".")) { data = false; body = b.toString(); say(out, "250 queued"); }
                        else if (hdr) { if (line.isEmpty()) hdr = false; else if (line.startsWith("Subject: ")) subject = line.substring(9); }
                        else b.append(line);
                        continue;
                    }
                    String u = line.toUpperCase();
                    if (u.startsWith("EHLO")) say(out, "250 fake");
                    else if (u.equals("AUTH LOGIN")) say(out, "334 VXNlcm5hbWU6");
                    else if (u.startsWith("RCPT")) { rcpt = line.substring(8).replaceAll("[<>]", ""); say(out, rcptReply); }
                    else if (u.startsWith("DATA")) { data = true; say(out, "354 go"); }
                    else if (u.startsWith("QUIT")) { say(out, "221 bye"); break; }
                    else if (u.startsWith("MAIL")) say(out, "250 ok");
                    else say(out, got.stream().filter(l -> l.matches("[A-Za-z0-9+/=]+") && !l.equals("QUIT")).count() < 2 ? "334 UGFzc3dvcmQ6" : "235 ok");
                }
            } catch (IOException ignored) { /* test server only */ }
        }
        @Override public void close() throws IOException { ss.close(); }
        private static void say(OutputStream o, String l) throws IOException { o.write((l + "\r\n").getBytes(StandardCharsets.US_ASCII)); o.flush(); }
    }

    private static Properties cfg(int port) {
        Properties p = new Properties();
        p.setProperty("mail.host", "127.0.0.1"); p.setProperty("mail.port", String.valueOf(port)); p.setProperty("mail.security", "none");
        p.setProperty("mail.from", "portal@example.test"); p.setProperty("mail.username", "test-user"); p.setProperty("mail.password", "test-pass");
        return p;
    }

    @Test
    public void sendsLoginSubjectRecipientAndBase64Body() throws Exception {
        try (Fake f = new Fake("250 ok")) {
            Thread t = new Thread(f); t.start();
            Mailer.send(cfg(f.port()), Collections.singletonList("emp@example.test"), "REQ12: request submitted", "Hello अ world");
            t.join(5000);
            assertEquals("emp@example.test", f.rcpt);
            assertEquals("REQ12: request submitted", new String(Base64.getDecoder().decode(f.subject.replaceAll("^=\\?UTF-8\\?B\\?|\\?=$", "")), StandardCharsets.UTF_8));
            assertEquals("Hello अ world", new String(Base64.getDecoder().decode(f.body), StandardCharsets.UTF_8));
            assertTrue("AUTH LOGIN must be used", f.got.contains("AUTH LOGIN"));
        }
    }

    @Test
    public void wrongReplyCodeIsLoggedAndNeverThrownByDeliver() throws Exception {
        List<String> logged = new ArrayList<>();
        Logger log = Logger.getLogger("com.jindal.portal.notify");
        Handler h = new Handler() {
            @Override public void publish(LogRecord r) { logged.add(r.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        log.addHandler(h);
        try (Fake f = new Fake("550 no such user")) {
            Thread t = new Thread(f); t.start();
            try { Mailer.send(cfg(f.port()), Collections.singletonList("emp@example.test"), "s", "b"); fail("a 550 reply must fail the send"); }
            catch (IOException expected) { assertTrue(expected.getMessage().contains("550")); }
        }
        try (Fake f = new Fake("550 no such user")) {
            Thread t = new Thread(f); t.start();
            Notifier.deliver(cfg(f.port()), "10001", "emp@example.test", "REQ12", "s", "b");   // must not throw
        }
        log.removeHandler(h);
        assertTrue("the failure must be logged", logged.stream().anyMatch(m -> m != null && m.contains("failed")));
    }
}
