import java.io.FileInputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.mindrot.jbcrypt.BCrypt;

/**
 * One-off migration: replaces every plain-text value in user.password and global_user.password with its
 * BCrypt hash (cost 10, as UserOps uses), so people keep signing in with the same password but a leaked
 * database no longer shows it. Rows that are empty or already BCrypt are left alone; running it twice is
 * harmless. Each UPDATE only applies if the row still holds the value that was read.
 *
 * Run (Java 11+, from the project folder):
 *   java -cp "<jbcrypt-0.4.jar>;<mysql-connector-j-8.0.33.jar>" tools/HashLegacyPasswords.java <conn.properties> [--dry-run]
 * conn.properties: url=jdbc:mysql://127.0.0.1:3306/<db>?...  user=...  password=...   (an account allowed to UPDATE those tables)
 */
public class HashLegacyPasswords {
    static final String[][] TABLES = {{"user", "user_pk_id"}, {"global_user", "user_pk_id"}};

    static boolean isBcrypt(String s) {
        return s.startsWith("$2a$") || s.startsWith("$2b$") || s.startsWith("$2y$");
    }

    public static void main(String[] args) throws Exception {
        Properties p = new Properties();
        try (FileInputStream in = new FileInputStream(args[0])) { p.load(in); }
        boolean dryRun = args.length > 1 && args[1].equals("--dry-run");
        String url = p.getProperty("url"), user = p.getProperty("user"), pass = p.getProperty("password");

        // self-check of the hashing used below
        String probe = BCrypt.hashpw("Probe#1", BCrypt.gensalt(10));
        if (!BCrypt.checkpw("Probe#1", probe) || BCrypt.checkpw("probe#1", probe) || !isBcrypt(probe)) throw new IllegalStateException("BCrypt self-check failed");

        for (String[] t : TABLES) {
            List<Object[]> todo = new ArrayList<>();
            try (Connection c = DriverManager.getConnection(url, user, pass);
                 PreparedStatement s = c.prepareStatement("SELECT " + t[1] + ", password FROM " + t[0] + " WHERE password IS NOT NULL AND password <> ''");
                 ResultSet r = s.executeQuery()) {
                while (r.next()) if (!isBcrypt(r.getString(2))) todo.add(new Object[]{r.getInt(1), r.getString(2)});
            }
            System.out.println(t[0] + ": " + todo.size() + " plain-text password(s)" + (dryRun ? " (dry run, nothing changed)" : ""));
            if (dryRun || todo.isEmpty()) continue;

            AtomicInteger done = new AtomicInteger(), skipped = new AtomicInteger(), failed = new AtomicInteger();
            int threads = Math.max(1, Runtime.getRuntime().availableProcessors());
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            int chunk = (todo.size() + threads - 1) / threads;
            for (int i = 0; i < todo.size(); i += chunk) {
                List<Object[]> part = todo.subList(i, Math.min(todo.size(), i + chunk));
                pool.execute(() -> {
                    try (Connection c = DriverManager.getConnection(url, user, pass);
                         PreparedStatement u = c.prepareStatement("UPDATE " + t[0] + " SET password = ? WHERE " + t[1] + " = ? AND password = BINARY ?")) {
                        for (Object[] row : part) {
                            String plain = (String) row[1], hash = BCrypt.hashpw(plain, BCrypt.gensalt(10));
                            if (!BCrypt.checkpw(plain, hash)) { failed.incrementAndGet(); continue; }
                            u.setString(1, hash);
                            u.setInt(2, (Integer) row[0]);
                            u.setString(3, plain);
                            if (u.executeUpdate() == 1) done.incrementAndGet(); else skipped.incrementAndGet();
                            int n = done.get();
                            if (n % 500 == 0) System.out.println("  " + t[0] + ": " + n + " hashed...");
                        }
                    } catch (Exception e) {
                        failed.addAndGet(1);
                        System.out.println("  " + t[0] + ": worker stopped: " + e);
                    }
                });
            }
            pool.shutdown();
            pool.awaitTermination(2, TimeUnit.HOURS);
            System.out.println(t[0] + ": hashed " + done + ", changed meanwhile (left alone) " + skipped + ", errors " + failed);
        }
    }
}
