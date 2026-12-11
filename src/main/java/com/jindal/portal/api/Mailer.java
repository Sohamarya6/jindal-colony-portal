package com.jindal.portal.api;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal SMTP client (no external library: none is available offline). Supports plain, STARTTLS and implicit-SSL
 * connections and AUTH LOGIN. Plain-text UTF-8 mail only. Callers run it on the notification thread, never on a request.
 */
final class Mailer {
    private Mailer() { }

    private static final class Conn {
        Socket socket; BufferedReader in; OutputStream out;
        void open(Socket s) throws IOException {
            socket = s; s.setSoTimeout(20000);
            in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            out = s.getOutputStream();
        }
        /** Reads a (possibly multi-line) reply and returns its code; throws when it is not the expected class. */
        int reply(int okFrom, int okTo) throws IOException {
            String line; int code = 0;
            do {
                line = in.readLine();
                if (line == null || line.length() < 3) throw new IOException("SMTP connection closed");
                code = Integer.parseInt(line.substring(0, 3));
            } while (line.length() > 3 && line.charAt(3) == '-');
            if (code < okFrom || code > okTo) throw new IOException("SMTP error " + code);
            return code;
        }
        int cmd(String line, int okFrom, int okTo) throws IOException {
            out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8)); out.flush();
            return reply(okFrom, okTo);
        }
    }

    /**
     * TLS socket that also checks the certificate belongs to the configured mail host (HTTPS-style host name check), so the SMTP login cannot
     * be read by an impostor. If the check fails the handshake throws an IOException: the mail is not sent and there is no unchecked fallback.
     */
    private static SSLSocket tls(Socket s, String host, int port) throws IOException {
        SSLSocket t = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(s, host, port, true);
        javax.net.ssl.SSLParameters p = t.getSSLParameters();
        p.setEndpointIdentificationAlgorithm("HTTPS");
        t.setSSLParameters(p);
        return t;
    }

    private static String clean(String v) { return v.replaceAll("[\\r\\n]", " ").trim(); }

    static void send(Properties cfg, List<String> to, String subject, String body) throws IOException {
        String host = cfg.getProperty("mail.host"), from = clean(cfg.getProperty("mail.from", ""));
        int port = Integer.parseInt(cfg.getProperty("mail.port", "587").trim());
        String security = cfg.getProperty("mail.security", "starttls").trim().toLowerCase();
        String user = cfg.getProperty("mail.username", "").trim(), pass = cfg.getProperty("mail.password", "");
        Socket raw = new Socket();
        Conn c = new Conn();
        try {   // connect is inside the try so the socket is closed if it fails
            raw.connect(new InetSocketAddress(host.trim(), port), 15000);
            c.open("ssl".equals(security) ? tls(raw, host.trim(), port) : raw);
            c.reply(220, 220);
            c.cmd("EHLO portal", 250, 250);
            if ("starttls".equals(security)) {
                c.cmd("STARTTLS", 220, 220);
                SSLSocket tls = tls(c.socket, host.trim(), port);
                tls.startHandshake();
                c.open(tls);
                c.cmd("EHLO portal", 250, 250);
            }
            if (!user.isEmpty()) {
                c.cmd("AUTH LOGIN", 334, 334);
                c.cmd(Base64.getEncoder().encodeToString(user.getBytes(StandardCharsets.UTF_8)), 334, 334);
                c.cmd(Base64.getEncoder().encodeToString(pass.getBytes(StandardCharsets.UTF_8)), 235, 235);
            }
            c.cmd("MAIL FROM:<" + from + ">", 250, 250);
            StringBuilder rcpt = new StringBuilder();
            for (String t : to) { c.cmd("RCPT TO:<" + clean(t) + ">", 250, 251); rcpt.append(rcpt.length() > 0 ? ", " : "").append(clean(t)); }
            c.cmd("DATA", 354, 354);
            String msg = "From: " + from + "\r\nTo: " + rcpt + "\r\nSubject: =?UTF-8?B?" + Base64.getEncoder().encodeToString(clean(subject).getBytes(StandardCharsets.UTF_8)) + "?=\r\n"
                    + "Date: " + java.time.ZonedDateTime.now().format(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME) + "\r\nMIME-Version: 1.0\r\n"
                    + "Content-Type: text/plain; charset=UTF-8\r\nContent-Transfer-Encoding: base64\r\n\r\n"
                    + Base64.getMimeEncoder(76, "\r\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(body.getBytes(StandardCharsets.UTF_8)) + "\r\n.\r\n";
            c.out.write(msg.getBytes(StandardCharsets.US_ASCII)); c.out.flush();
            c.reply(250, 250);
            try { c.cmd("QUIT", 200, 299); } catch (IOException ignored) { /* message already accepted */ }
        } finally {
            try { raw.close(); } catch (IOException ignored) { /* closing */ }
        }
    }
}
