package booking.railway;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.stereotype.Service;

/**
 * Search (Master Prompt 8.2). Availability is read with the AVAILABILITY VIEW pattern: informative only,
 * may change before the user books; the hold statement decides. Fares come from FareCalculator and the
 * booking window from BookingWindow (DB clock, plus the Tatkal demo override).
 */
@Service
public class SearchService {

    private static final Pattern CODE = Pattern.compile("^[A-Z]{1,5}$");

    public record ClassOffer(String classCode, String quota, String availability, int available,
                             FareCalculator.Fare fare, String window, LocalDateTime opensAt, LocalDateTime closesAt,
                             boolean bookable) {
    }

    public record TrainResult(int runId, String trainNo, String trainName, String trainType, LocalDate runDate,
                              String fromCode, String fromName, String toCode, String toName,
                              LocalDateTime departure, LocalDateTime arrival, long durationMinutes, int distanceKm,
                              String runningDays, List<ClassOffer> classes) {
    }

    public record SearchResult(LocalDateTime serverTime, String quota, String note, List<TrainResult> trains) {
    }

    private final DataSource dataSource;
    private final RunRepository runs;
    private final RulesProvider rulesProvider;

    public SearchService(DataSource dataSource, RunRepository runs, RulesProvider rulesProvider) {
        this.dataSource = dataSource;
        this.runs = runs;
        this.rulesProvider = rulesProvider;
    }

    public List<RunRepository.Station> stations(String q) throws SQLException {
        String s = q == null ? "" : q.trim();
        if (s.isEmpty() || s.length() > 40) {
            throw ApiException.badRequest("QUERY_INVALID", "Type 1 to 40 characters.");
        }
        try (Connection c = dataSource.getConnection()) {
            return runs.stations(c, s, 15);
        }
    }

    public static String requireCode(String code, String field) {
        if (code == null || !CODE.matcher(code).matches()) {
            throw ApiException.badRequest(field.toUpperCase() + "_INVALID", field + ": station code, 1-5 capital letters.");
        }
        return code;
    }

    public SearchResult search(String from, String to, LocalDate date, String quotaText, String classFilter)
            throws SQLException {
        requireCode(from, "from");
        requireCode(to, "to");
        if (from.equals(to)) {
            throw ApiException.badRequest("SAME_STATION", "From and To must differ.");
        }
        if (date == null) {
            throw ApiException.badRequest("DATE_INVALID", "date is required (YYYY-MM-DD).");
        }
        Quota quota = parseQuota(quotaText == null ? "GENERAL" : quotaText);
        if (classFilter != null && !classFilter.isEmpty() && !RailClasses.ALL.contains(classFilter)) {
            throw ApiException.badRequest("CLASS_INVALID", "Unknown class.");
        }
        RuleConfig rules = rulesProvider.get();
        FareCalculator fares = new FareCalculator(rules);
        BookingWindow window = new BookingWindow(rules);

        try (Connection c = dataSource.getConnection()) {
            LocalDateTime now = DbClock.now(c);
            List<TrainResult> out = new ArrayList<>();
            for (RunRepository.Leg leg : runs.findLegs(c, from, to, date)) {
                Map<String, Integer> avail = runs.availability(c, leg.runId());
                boolean override = runs.tatkalOverrideActive(c, leg.runId());
                List<ClassOffer> offers = new ArrayList<>();
                for (RunRepository.RunClass rc : runs.classes(c, leg.runId())) {
                    if (classFilter != null && !classFilter.isEmpty() && !classFilter.equals(rc.classCode())) {
                        continue;
                    }
                    offers.add(offer(rc.classCode(), quota, leg, avail, override, now, fares, window));
                }
                long minutes = Duration.between(leg.departure(), leg.arrival()).toMinutes();
                out.add(new TrainResult(leg.runId(), leg.trainNo(), leg.trainName(), leg.trainType(), leg.runDate(),
                        leg.fromCode(), leg.fromName(), leg.toCode(), leg.toName(), leg.departure(), leg.arrival(),
                        minutes, leg.distanceKm(), "Daily (demo timetable)", offers));
            }
            return new SearchResult(now, quota.name(),
                    "Availability may change. Trains, timetables and fares are synthetic demo data.", out);
        }
    }

    /** Availability for one run and class (GET /api/runs/{id}/availability). */
    public ClassOffer availability(int runId, String classCode, String quotaText) throws SQLException {
        if (classCode == null || !RailClasses.ALL.contains(classCode)) {
            throw ApiException.badRequest("CLASS_INVALID", "Unknown class.");
        }
        Quota quota = parseQuota(quotaText == null ? "GENERAL" : quotaText);
        RuleConfig rules = rulesProvider.get();
        try (Connection c = dataSource.getConnection()) {
            if (!runs.runExists(c, runId)) {
                throw ApiException.notFound("Train run");
            }
            boolean hasClass = runs.classes(c, runId).stream().anyMatch(rc -> rc.classCode().equals(classCode));
            if (!hasClass) {
                throw ApiException.notFound("Class on this run");
            }
            LocalDateTime dep = runs.departureFromOrigin(c, runId).orElseThrow();
            int count = runs.availability(c, runId).getOrDefault(classCode + "|" + quota.name(), 0);
            BookingWindow.Result w = new BookingWindow(rules)
                    .evaluateWithDemoOverride(DbClock.now(c), classCode, quota, dep, runs.tatkalOverrideActive(c, runId));
            return new ClassOffer(classCode, quota.name(), text(w, count), count, null, w.state().name(),
                    w.opensAt(), w.closesAt(), w.isOpen() && count > 0);
        }
    }

    /**
     * Coach/berth map for one run, class and quota (GET /api/runs/{id}/berths, Step 12a). Read-only view:
     * each berth AVAILABLE or TAKEN at the instant of the read. Choosing a berth here reserves nothing.
     */
    public Map<String, Object> berthMap(int runId, String classCode, String quotaText) throws SQLException {
        if (classCode == null || !RailClasses.ALL.contains(classCode)) {
            throw ApiException.badRequest("CLASS_INVALID", "Unknown class.");
        }
        Quota quota = parseQuota(quotaText == null ? "GENERAL" : quotaText);
        try (Connection c = dataSource.getConnection()) {
            if (!runs.runExists(c, runId)) {
                throw ApiException.notFound("Train run");
            }
            if (runs.classes(c, runId).stream().noneMatch(rc -> rc.classCode().equals(classCode))) {
                throw ApiException.notFound("Class on this run");
            }
            Map<String, List<Map<String, Object>>> coaches = new java.util.LinkedHashMap<>();
            int free = 0;
            for (RunRepository.MapBerth b : runs.berthMap(c, runId, classCode, quota.name())) {
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("berth", b.berthNo());
                m.put("type", b.berthType());
                m.put("status", b.available() ? "AVAILABLE" : "TAKEN");
                coaches.computeIfAbsent(b.coachNo(), k -> new ArrayList<>()).add(m);
                if (b.available()) {
                    free++;
                }
            }
            List<Map<String, Object>> list = new ArrayList<>();
            coaches.forEach((coach, berths) -> list.add(Map.of("coach", coach, "berths", berths)));
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("runId", runId);
            out.put("classCode", classCode);
            out.put("quota", quota.name());
            out.put("serverTime", DbClock.now(c));
            out.put("available", free);
            out.put("note", "Shown as of now; another user may take a berth before you hold it.");
            out.put("coaches", list);
            return out;
        }
    }

    private static ClassOffer offer(String cls, Quota quota, RunRepository.Leg leg, Map<String, Integer> avail,
                                    boolean override, LocalDateTime now, FareCalculator fares, BookingWindow window) {
        BookingWindow.Result w = window.evaluateWithDemoOverride(now, cls, quota, leg.departureFromOrigin(), override);
        if (w.state() == BookingWindow.State.NOT_OFFERED) {
            return new ClassOffer(cls, quota.name(), "NOT OFFERED", 0, null, w.state().name(), null, null, false);
        }
        int count = avail.getOrDefault(cls + "|" + quota.name(), 0);
        FareCalculator.Fare fare = fares.perPassenger(cls, quota, Math.max(1, leg.distanceKm()));
        return new ClassOffer(cls, quota.name(), text(w, count), count, fare, w.state().name(), w.opensAt(),
                w.closesAt(), w.isOpen() && count > 0);
    }

    private static String text(BookingWindow.Result w, int count) {
        if (w.state() == BookingWindow.State.NOT_OFFERED) {
            return "NOT OFFERED";
        }
        return count > 0 ? "AVAILABLE-" + count : "NOT AVAILABLE";
    }

    static Quota parseQuota(String q) {
        try {
            return Quota.parse(q);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("QUOTA_INVALID", "Quota must be GENERAL or TATKAL.");
        }
    }
}
