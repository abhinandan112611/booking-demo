package booking.railway;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Shared helpers for the reservation integration tests (addsdb_test only). */
final class Fixture {

    private Fixture() {
    }

    static ReservationService service(int holdSeconds) {
        return new ReservationService(TestDb.dataSource(), new RunRepository(), new ReservationRepository(),
                new RulesProvider(TestDb.dataSource()), holdSeconds, 3);
    }

    static LocalDate today() throws SQLException {
        try (Connection c = TestDb.dataSource().getConnection()) {
            return DbClock.now(c).toLocalDate();
        }
    }

    static int runId(String trainNo, LocalDate runDate) throws SQLException {
        try (Connection c = TestDb.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT tr.id FROM train_runs tr JOIN resources r ON r.id = tr.train_id WHERE r.train_no = ? AND tr.run_date = ?")) {
            ps.setString(1, trainNo);
            ps.setObject(2, runDate);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("no run " + trainNo + " " + runDate);
                }
                return rs.getInt(1);
            }
        }
    }

    /** A user as the session lookup would return it (read from the DB). */
    static CurrentUser user(int id) throws SQLException {
        try (Connection c = TestDb.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT id, name, email, aadhaar_verified FROM users WHERE id = ?")) {
            ps.setInt(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new CurrentUser(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getBoolean(4));
            }
        }
    }

    /** Load-test user number k (1..10000): users are 'Demo User 0000k', aadhaar_verified = true. */
    static CurrentUser loadUser(int k) throws SQLException {
        try (Connection c = TestDb.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT id FROM users WHERE email = ?")) {
            ps.setString(1, String.format("user%05d@adds-demo.invalid", k));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return user(rs.getInt(1));
            }
        }
    }

    static List<BookingValidator.Passenger> passengers(int n, String pref) {
        String[] names = {"Asha Rao", "Ravi Kumar", "Meena Iyer", "John Dsouza", "Farah Khan", "Kiran Patil"};
        List<BookingValidator.Passenger> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(new BookingValidator.Passenger(names[i], 30 + i, i % 2 == 0 ? "F" : "M", pref));
        }
        return out;
    }

    static ReservationService.HoldRequest hold(int runId, String cls, String quota, int n, String pref) {
        return new ReservationService.HoldRequest(runId, cls, quota, "NDLS", "PNBE", passengers(n, pref));
    }

    /** First and last station codes of a train. */
    static String[] endpoints(String trainNo) throws SQLException {
        try (Connection c = TestDb.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT (SELECT s.code FROM train_stops t JOIN stations s ON s.id = t.station_id WHERE t.train_id = r.id ORDER BY t.stop_seq LIMIT 1), "
                   + "(SELECT s.code FROM train_stops t JOIN stations s ON s.id = t.station_id WHERE t.train_id = r.id ORDER BY t.stop_seq DESC LIMIT 1) "
                   + "FROM resources r WHERE r.train_no = ?")) {
            ps.setString(1, trainNo);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new String[] {rs.getString(1), rs.getString(2)};
            }
        }
    }

    static ReservationService.HoldRequest hold(String trainNo, int runId, String cls, String quota, int n, String pref)
            throws SQLException {
        String[] e = endpoints(trainNo);
        return new ReservationService.HoldRequest(runId, cls, quota, e[0], e[1], passengers(n, pref));
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    static void openTatkal(int runId, int minutes) throws SQLException {
        TestDb.exec("INSERT INTO tatkal_demo_override (run_id, open_until) VALUES (?, now() + make_interval(mins => ?)) "
                + "ON CONFLICT (run_id) DO UPDATE SET open_until = EXCLUDED.open_until", runId, minutes);
    }

    static long free(int runId, String cls, String quota) throws SQLException {
        return TestDb.count("SELECT count(*) FROM slots WHERE run_id = ? AND class_code = ? AND quota = ? "
                + "AND status = 'AVAILABLE' AND (held_until IS NULL OR held_until < now())", runId, cls, quota);
    }
}
