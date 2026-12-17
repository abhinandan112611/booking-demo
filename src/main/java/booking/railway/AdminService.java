package booking.railway;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/**
 * Demo-only admin functions (profile "demo"). Every call needs the ADMIN_TOKEN environment value in the
 * X-Admin-Token header; with no token configured every admin call is refused. Read-only views plus two
 * demo writes: a Tatkal override for one run, and a reset that refuses unless the database is addsdb_test.
 */
@Service
@Profile("demo")
public class AdminService {

    private static final Logger log = LoggerFactory.getLogger(AdminService.class);
    public static final String TEST_DB = "addsdb_test";

    /** The engine invariant (Master Prompt 5.3): berths with more than one CONFIRMED booking. 0 = PASS. */
    public static final String INVARIANT_SQL = "SELECT count(*) FROM (SELECT slot_id FROM bookings WHERE status = 'CONFIRMED' "
            + "GROUP BY slot_id HAVING COUNT(*) > 1) d";

    private final DataSource dataSource;
    private final byte[] token;

    public AdminService(DataSource dataSource, @Value("${adds.admin.token:}") String token) {
        this.dataSource = dataSource;
        this.token = token == null ? new byte[0] : token.getBytes(StandardCharsets.UTF_8);
    }

    /** Constant-time token check; no token configured = admin disabled. */
    public void requireAdmin(String given) {
        if (token.length == 0) {
            throw ApiException.forbidden("ADMIN_DISABLED", "Admin is disabled: no ADMIN_TOKEN is set.");
        }
        byte[] g = given == null ? new byte[0] : given.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(token, g)) {
            throw ApiException.forbidden("ADMIN_TOKEN_INVALID", "Admin token is wrong.");
        }
    }

    public Map<String, Object> summary() throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("database", scalar(st, "SELECT current_database()"));
            out.put("serverTime", ((java.sql.Timestamp) scalar(st, "SELECT localtimestamp")).toLocalDateTime());
            long inv = ((Number) scalar(st, INVARIANT_SQL)).longValue();
            out.put("invariantRows", inv);
            out.put("invariant", inv == 0 ? "PASS" : "FAIL");
            Map<String, Object> counts = new LinkedHashMap<>();
            for (String t : new String[] {"stations", "resources", "train_runs", "slots", "users", "reservations", "bookings",
                                          "booking_drafts", "payments", "idempotency_keys", "config_rules"}) {
                counts.put(t, scalar(st, "SELECT count(*) FROM " + t));
            }
            out.put("counts", counts);
            out.put("slotsHeldNow", scalar(st, "SELECT count(*) FROM slots WHERE held_until > now() AND status = 'AVAILABLE'"));
            out.put("slotsBooked", scalar(st, "SELECT count(*) FROM slots WHERE status = 'BOOKED'"));
            out.put("bookingsByStatus", groups(st, "SELECT status, count(*) FROM bookings GROUP BY status ORDER BY status"));
            out.put("reservationsByStatus", groups(st, "SELECT status, count(*) FROM reservations GROUP BY status ORDER BY status"));
            out.put("paymentsByStatus", groups(st, "SELECT status, count(*) FROM payments GROUP BY status ORDER BY status"));
            out.put("draftsByState", groups(st, "SELECT state, count(*) FROM booking_drafts GROUP BY state ORDER BY state"));
            out.put("rulesNeedingVerification", scalar(st, "SELECT count(*) FROM config_rules WHERE needs_verify"));
            return out;
        }
    }

    /** Latest reservations, without names, emails or mobiles (user id only). */
    public List<Map<String, Object>> recent(int limit) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT r.pnr, r.user_id, t.train_no, r.class_code, r.quota, r.status, r.total_fare, "
              + "(SELECT count(*) FROM bookings b WHERE b.reservation_id = r.id) AS passengers, r.created_at "
              + "FROM reservations r JOIN train_runs tr ON tr.id = r.run_id JOIN resources t ON t.id = tr.train_id "
              + "ORDER BY r.id DESC LIMIT ?")) {
            ps.setInt(1, Math.max(1, Math.min(limit, 100)));
            return rows(ps);
        }
    }

    public List<Map<String, Object>> runs(String trainNo) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT tr.id AS run_id, t.train_no, tr.run_date, "
              + "(SELECT open_until FROM tatkal_demo_override o WHERE o.run_id = tr.id AND o.open_until > now()) AS tatkal_open_until "
              + "FROM train_runs tr JOIN resources t ON t.id = tr.train_id WHERE t.train_no = ? ORDER BY tr.run_date")) {
            ps.setString(1, trainNo);
            return rows(ps);
        }
    }

    /** Demo override: keeps Tatkal open for one run for the given minutes (1-120). */
    public Map<String, Object> openTatkal(int runId, int minutes) throws SQLException {
        if (minutes < 1 || minutes > 120) {
            throw ApiException.badRequest("MINUTES_INVALID", "Minutes must be 1 to 120.");
        }
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO tatkal_demo_override (run_id, open_until) "
              + "SELECT id, now() + make_interval(mins => ?) FROM train_runs WHERE id = ? "
              + "ON CONFLICT (run_id) DO UPDATE SET open_until = EXCLUDED.open_until RETURNING open_until")) {
            ps.setInt(1, minutes);
            ps.setInt(2, runId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw ApiException.notFound("Run");
                }
                log.info("event=ADMIN_TATKAL_OVERRIDE run_id={} minutes={}", runId, minutes);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("runId", runId);
                out.put("openUntil", rs.getObject(1, java.time.OffsetDateTime.class));
                out.put("note", "Demo override: Tatkal treated as open for this run.");
                return out;
            }
        }
    }

    /** Clears bookings and frees every berth. Refuses unless the connected database is addsdb_test. */
    public Map<String, Object> reset() throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            String db = (String) scalar(st, "SELECT current_database()");
            if (!TEST_DB.equals(db)) {
                throw ApiException.forbidden("RESET_REFUSED", "Reset runs only on " + TEST_DB + ", not on " + db + ".");
            }
            c.setAutoCommit(false);
            try {
                st.execute("SET LOCAL statement_timeout = '60s'");
                st.execute("TRUNCATE payments, bookings, reservations, booking_drafts, idempotency_keys, tatkal_demo_override, "
                        + "sessions RESTART IDENTITY");
                st.execute("UPDATE slots SET status = 'AVAILABLE', held_by = NULL, held_until = NULL "
                        + "WHERE status <> 'AVAILABLE' OR held_by IS NOT NULL OR held_until IS NOT NULL");
                st.execute("ALTER SEQUENCE pnr_seq RESTART");
                st.execute("ALTER SEQUENCE payment_txn_seq RESTART");
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
            log.warn("event=ADMIN_RESET database={}", db);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("database", db);
            out.put("reset", true);
            out.put("note", "Bookings, payments, drafts, keys, overrides and sessions cleared; all berths free.");
            return out;
        }
    }

    private static Object scalar(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getObject(1);
        }
    }

    private static Map<String, Object> groups(Statement st, String sql) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                m.put(rs.getString(1), rs.getLong(2));
            }
        }
        return m;
    }

    private static List<Map<String, Object>> rows(PreparedStatement ps) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            ResultSetMetaData md = rs.getMetaData();
            while (rs.next()) {
                Map<String, Object> m = new LinkedHashMap<>();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    Object v = rs.getObject(i);
                    m.put(md.getColumnLabel(i), v instanceof java.sql.Timestamp ts ? ts.toLocalDateTime()
                            : v instanceof java.sql.Date d ? d.toLocalDate() : v);
                }
                out.add(m);
            }
        }
        return out;
    }
}
