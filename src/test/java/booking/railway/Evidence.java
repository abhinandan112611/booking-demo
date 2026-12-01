package booking.railway;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/** One timestamped evidence log per scenario run (evidence/&lt;name&gt;-&lt;utc stamp&gt;.log). No secrets are written. */
final class Evidence implements AutoCloseable {

    private final PrintWriter out;
    final Path file;

    /** Files are written only with -Dadds.evidence=true, so plain test runs do not add evidence files. */
    static boolean enabled() {
        return Boolean.getBoolean("adds.evidence");
    }

    Evidence(String name) throws IOException {
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(Instant.now());
        if (enabled()) {
            file = Path.of("evidence", name + "-" + stamp + ".log");
            Files.createDirectories(file.getParent());
            out = new PrintWriter(Files.newBufferedWriter(file));
        } else {
            file = null;
            out = null;
        }
        log("Environment: " + System.getProperty("os.name") + ", Java " + System.getProperty("java.version")
                + ", database addsdb_test");
    }

    synchronized void log(String msg) {
        String line = "[" + Instant.now() + "] " + msg;
        System.out.println(line);
        if (out != null) {
            out.println(line);
            out.flush();
        }
    }

    /** Writes the invariant line and the RESULT line (every log ends with both). */
    void finish(int doubleBooked, boolean pass, String resultText) {
        log("INVARIANT: berths with more than one CONFIRMED booking = " + doubleBooked
                + (doubleBooked == 0 ? " (0 rows: PASS)" : " (DOUBLE BOOKING)"));
        log("RESULT: " + (pass && doubleBooked == 0 ? "PASS" : "FAIL") + " - " + resultText);
    }

    @Override
    public void close() {
        if (out != null) {
            out.close();
        }
    }
}
