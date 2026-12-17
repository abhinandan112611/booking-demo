package booking.railway;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;

/**
 * Integration-test database: ALWAYS addsdb_test (never addsdb, never bookingdb). Same session settings as
 * the application pool (Asia/Kolkata, the three timeouts). reset() repeats sql/adds_reset_test.sql and
 * refuses to run unless current_database() = 'addsdb_test'.
 */
final class TestDb {

    static final String URL = "jdbc:postgresql://localhost:5432/addsdb_test";
    private static HikariDataSource shared;

    private TestDb() {
    }

    static synchronized DataSource dataSource() {
        if (shared == null) {
            shared = create(20, 3000);
        }
        return shared;
    }

    /** A separate pool, e.g. a deliberately small one for the pool-exhaustion scenario. */
    static HikariDataSource create(int maxPool, long connectionTimeoutMs) {
        String user = System.getenv("DB_USER");
        String password = System.getenv("DB_PASSWORD");
        if (user == null || password == null) {
            throw new IllegalStateException("Set DB_USER and DB_PASSWORD environment variables");
        }
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(URL);
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(maxPool);
        cfg.setMinimumIdle(1);
        cfg.setConnectionTimeout(connectionTimeoutMs);
        cfg.setPoolName("adds-test-pool");
        cfg.setConnectionInitSql("SET TIME ZONE 'Asia/Kolkata'; SET lock_timeout = '2s'; "
                + "SET statement_timeout = '5s'; SET idle_in_transaction_session_timeout = '10s'");
        HikariDataSource ds = new HikariDataSource(cfg);
        try (Connection c = ds.getConnection()) {
            requireTestDb(c);
        } catch (SQLException e) {
            ds.close();
            throw new IllegalStateException("cannot open addsdb_test", e);
        }
        return ds;
    }

    static void requireTestDb(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT current_database()")) {
            rs.next();
            if (!"addsdb_test".equals(rs.getString(1))) {
                throw new IllegalStateException("refusing: tests run only on addsdb_test, not " + rs.getString(1));
            }
        }
    }

    /** Clears booking state on addsdb_test (same statements as sql/adds_reset_test.sql). */
    static void reset() throws SQLException {
        try (Connection c = dataSource().getConnection(); Statement st = c.createStatement()) {
            requireTestDb(c);
            c.setAutoCommit(false);
            try {
                st.execute("SET LOCAL statement_timeout = '60s'");
                st.execute("TRUNCATE payments, bookings, reservations, booking_drafts, idempotency_keys, tatkal_demo_override, "
                        + "sessions RESTART IDENTITY");
                st.execute("UPDATE slots SET status = 'AVAILABLE', held_by = NULL, held_until = NULL "
                        + "WHERE status <> 'AVAILABLE' OR held_by IS NOT NULL OR held_until IS NOT NULL");
                st.execute("ALTER SEQUENCE pnr_seq RESTART");
                st.execute("ALTER SEQUENCE payment_txn_seq RESTART");
                st.execute("CREATE UNIQUE INDEX IF NOT EXISTS one_confirmed_booking_per_slot "
                        + "ON bookings (slot_id) WHERE status = 'CONFIRMED'");
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    /** INVARIANT query (Master Prompt 5.3): number of berths with more than one CONFIRMED booking. 0 = PASS. */
    static int doubleBookedSlots() throws SQLException {
        try (Connection c = dataSource().getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM (SELECT slot_id FROM bookings WHERE status='CONFIRMED' "
                     + "GROUP BY slot_id HAVING COUNT(*) > 1) d")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    static long count(String sql, Object... params) throws SQLException {
        try (Connection c = dataSource().getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    static void exec(String sql, Object... params) throws SQLException {
        try (Connection c = dataSource().getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            requireTestDb(c);
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }
}
