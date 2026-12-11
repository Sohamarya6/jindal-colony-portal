import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

/** Test-only SMTP sink: accepts any mail on the given port and appends "RCPT <addr>" and "SUBJECT <raw header>" lines to the log file. Run: java tests/FakeSmtp.java 2525 out.log */
public class FakeSmtp {
    public static void main(String[] a) throws Exception {
        Path log = Paths.get(a[1]);
        try (ServerSocket ss = new ServerSocket(Integer.parseInt(a[0]), 50, InetAddress.getLoopbackAddress())) {
            while (true) {
                try (Socket s = ss.accept()) {
                    BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                    OutputStream out = s.getOutputStream();
                    send(out, "220 fake ready");
                    String line; boolean data = false; StringBuilder rec = new StringBuilder();
                    while ((line = in.readLine()) != null) {
                        if (data) {
                            if (line.equals(".")) { data = false; send(out, "250 queued"); Files.write(log, (rec + "END\n").getBytes(), StandardOpenOption.CREATE, StandardOpenOption.APPEND); rec.setLength(0); }
                            else if (line.startsWith("Subject:")) rec.append("SUBJECT ").append(line).append('\n');
                            else if (!line.contains(":") && line.matches("[A-Za-z0-9+/=]+")) rec.append("BODY64 ").append(line).append('\n');
                            continue;
                        }
                        String u = line.toUpperCase();
                        if (u.startsWith("EHLO")) send(out, "250 fake");
                        else if (u.startsWith("MAIL")) send(out, "250 ok");
                        else if (u.startsWith("RCPT")) { rec.append("RCPT ").append(line.substring(8).replaceAll("[<>]", "")).append('\n'); send(out, "250 ok"); }
                        else if (u.startsWith("DATA")) { data = true; send(out, "354 go"); }
                        else if (u.startsWith("QUIT")) { send(out, "221 bye"); break; }
                        else send(out, "250 ok");
                    }
                } catch (IOException ignored) { }
            }
        }
    }
    static void send(OutputStream o, String l) throws IOException { o.write((l + "\r\n").getBytes()); o.flush(); }
}
