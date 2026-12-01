package booking.railway;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Repository;

/** Read-only SQL for stations, train runs, classes and availability counts. */
@Repository
public class RunRepository {

    /** One train run between two stops of the same train. Times are IST wall time from the timetable. */
    public record Leg(int runId, int trainId, String trainNo, String trainName, String trainType, LocalDate runDate,
                      int fromStationId, String fromCode, String fromName,
                      int toStationId, String toCode, String toName,
                      LocalDateTime departure, LocalDateTime arrival, LocalDateTime departureFromOrigin,
                      int distanceKm) {
    }

    public record Station(String code, String name, String zone) {
    }

    public record RunClass(String classCode, int coaches, int generalBerths, int tatkalBerths) {
    }

    private static final String LEG_SELECT =
        "SELECT tr.id, r.id, r.train_no, r.name, r.train_type, tr.run_date, "
      + "       fs.id, fs.code, fs.name, ts.id, ts.code, ts.name, "
      + "       (tr.run_date + f.day_offset) + f.dep_time, "
      + "       (tr.run_date + t.day_offset) + t.arr_time, "
      + "       (tr.run_date + o.day_offset) + o.dep_time, "
      + "       t.distance_km - f.distance_km "
      + "FROM train_stops f "
      + "JOIN train_stops t ON t.train_id = f.train_id AND t.stop_seq > f.stop_seq "
      + "JOIN stations fs ON fs.id = f.station_id "
      + "JOIN stations ts ON ts.id = t.station_id "
      + "JOIN resources r ON r.id = f.train_id "
      + "JOIN train_stops o ON o.train_id = r.id AND o.stop_seq = 1 "
      + "JOIN train_runs tr ON tr.train_id = r.id ";

    /** Trains from one station to another whose departure from the FROM station falls on the given date. */
    public List<Leg> findLegs(Connection c, String fromCode, String toCode, LocalDate date) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(LEG_SELECT
                + "WHERE fs.code = ? AND ts.code = ? AND tr.run_date = ?::date - f.day_offset "
                + "ORDER BY 13, r.train_no")) {
            ps.setString(1, fromCode);
            ps.setString(2, toCode);
            ps.setObject(3, date);
            return readLegs(ps);
        }
    }

    /** The leg of one run between two station codes, if the train stops at both in that order. */
    public Optional<Leg> findLeg(Connection c, int runId, String fromCode, String toCode) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(LEG_SELECT + "WHERE tr.id = ? AND fs.code = ? AND ts.code = ?")) {
            ps.setInt(1, runId);
            ps.setString(2, fromCode);
            ps.setString(3, toCode);
            List<Leg> legs = readLegs(ps);
            return legs.isEmpty() ? Optional.empty() : Optional.of(legs.get(0));
        }
    }

    /** Scheduled departure from the origin for a run (the instant the rules count from). */
    public Optional<LocalDateTime> departureFromOrigin(Connection c, int runId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT (tr.run_date + o.day_offset) + o.dep_time FROM train_runs tr "
              + "JOIN train_stops o ON o.train_id = tr.train_id AND o.stop_seq = 1 WHERE tr.id = ?")) {
            ps.setInt(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getObject(1, LocalDateTime.class)) : Optional.empty();
            }
        }
    }

    private static List<Leg> readLegs(PreparedStatement ps) throws SQLException {
        List<Leg> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new Leg(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getObject(6, LocalDate.class),
                        rs.getInt(7), rs.getString(8), rs.getString(9),
                        rs.getInt(10), rs.getString(11), rs.getString(12),
                        rs.getObject(13, LocalDateTime.class), rs.getObject(14, LocalDateTime.class),
                        rs.getObject(15, LocalDateTime.class), rs.getInt(16)));
            }
        }
        return out;
    }

    public List<RunClass> classes(Connection c, int runId) throws SQLException {
        List<RunClass> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT class_code, coaches, general_berths, tatkal_berths FROM run_classes WHERE run_id = ? "
              + "ORDER BY array_position(ARRAY['1A','2A','3A','3E','CC','SL','2S']::varchar[], class_code)")) {
            ps.setInt(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new RunClass(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)));
                }
            }
        }
        return out;
    }

    /**
     * AVAILABILITY VIEW pattern (Master Prompt 5.3): a plain read, never authoritative, may be stale the
     * instant it returns. Key "class|quota" -> berths that are AVAILABLE and not currently held.
     */
    public Map<String, Integer> availability(Connection c, int runId) throws SQLException {
        Map<String, Integer> out = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT class_code, quota, count(*) FILTER (WHERE status = 'AVAILABLE' "
              + "AND (held_until IS NULL OR held_until < now())) FROM slots WHERE run_id = ? GROUP BY class_code, quota")) {
            ps.setInt(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1) + "|" + rs.getString(2), rs.getInt(3));
                }
            }
        }
        return out;
    }

    /** One berth on the read-only coach map. */
    public record MapBerth(String coachNo, int berthNo, String berthType, boolean available) {
    }

    /**
     * AVAILABILITY VIEW pattern for the coach/berth map (Step 12a): a plain read of every berth of one
     * run/class/quota, available = not booked and not currently held. May be stale the instant it returns;
     * the hold (conditional UPDATE) decides.
     */
    public List<MapBerth> berthMap(Connection c, int runId, String classCode, String quota) throws SQLException {
        List<MapBerth> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT coach_no, berth_no, berth_type, (status = 'AVAILABLE' AND (held_until IS NULL OR held_until < now())) "
              + "FROM slots WHERE run_id = ? AND class_code = ? AND quota = ? "
              + "ORDER BY length(coach_no), coach_no, berth_no")) {
            ps.setInt(1, runId);
            ps.setString(2, classCode);
            ps.setString(3, quota);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new MapBerth(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getBoolean(4)));
                }
            }
        }
        return out;
    }

    public boolean runExists(Connection c, int runId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM train_runs WHERE id = ?")) {
            ps.setInt(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** True while an admin demo override keeps Tatkal open for this run (DB clock). */
    public boolean tatkalOverrideActive(Connection c, int runId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM tatkal_demo_override WHERE run_id = ? AND open_until > now()")) {
            ps.setInt(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Station autocomplete: code prefix or name substring, case-insensitive, LIKE wildcards escaped. */
    public List<Station> stations(Connection c, String q, int limit) throws SQLException {
        String esc = q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        List<Station> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT code, name, zone FROM stations WHERE code ILIKE ? || '%' OR name ILIKE '%' || ? || '%' "
              + "ORDER BY (upper(code) = upper(?)) DESC, (code ILIKE ? || '%') DESC, name LIMIT ?")) {
            ps.setString(1, esc);
            ps.setString(2, esc);
            ps.setString(3, q);
            ps.setString(4, esc);
            ps.setInt(5, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Station(rs.getString(1), rs.getString(2), rs.getString(3)));
                }
            }
        }
        return out;
    }
}
