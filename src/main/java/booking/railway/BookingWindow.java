package booking.railway;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

/**
 * When a reservation may be made (Master Prompt 7.1, 7.2; scenario R10). Pure function: the caller passes
 * "now" (read from the DATABASE clock, session zone Asia/Kolkata) and the scheduled departure from the
 * origin station; every number comes from config_rules via {@link RuleConfig}.
 *
 * <ul>
 *   <li>Journey date = date of departure from the origin (train_runs.run_date).</li>
 *   <li>Closing instant, same for both quotas: departure minus chart.hours_before_departure.
 *       The window is closed AT that instant (half-open interval [opensAt, closesAt)).</li>
 *   <li>GENERAL opens arp.days days before the journey date (journey date excluded) at arp.open_time.</li>
 *   <li>TATKAL opens tatkal.open_days_before days before the journey date at tatkal.open_time.ac for the
 *       classes in classes.ac, otherwise at tatkal.open_time.nonac. It stays open until the closing
 *       instant, which may fall on the journey day; there is no new opening on the journey day
 *       (R10 Option A). If the closing instant comes before the opening instant, the window never opens.</li>
 *   <li>1A has no Tatkal in ADDS: NOT_OFFERED.</li>
 * </ul>
 */
public final class BookingWindow {

    public enum State { OPEN, NOT_YET_OPEN, CLOSED, NOT_OFFERED }

    /** Result with the window bounds (both null when NOT_OFFERED). */
    public record Result(State state, LocalDateTime opensAt, LocalDateTime closesAt) {
        public boolean isOpen() {
            return state == State.OPEN;
        }
    }

    private final RuleConfig rules;

    public BookingWindow(RuleConfig rules) {
        if (rules == null) {
            throw new IllegalArgumentException("rules must not be null");
        }
        this.rules = rules;
    }

    /** The instant both quotas stop selling: departure minus the chart lead time. */
    public LocalDateTime closesAt(LocalDateTime departureFromOrigin) {
        return departureFromOrigin.minusHours(rules.integer("chart.hours_before_departure"));
    }

    /** The instant the quota starts selling for this class and journey date. */
    public LocalDateTime opensAt(String classCode, Quota quota, LocalDate journeyDate) {
        RailClasses.require(classCode);
        if (quota == Quota.GENERAL) {
            return journeyDate.minusDays(rules.integer("arp.days")).atTime(rules.time("arp.open_time"));
        }
        if (!RailClasses.offered(classCode, quota)) {
            throw new IllegalArgumentException("Tatkal is not offered for class " + classCode);
        }
        LocalTime t = RailClasses.isAc(rules, classCode)
                ? rules.time("tatkal.open_time.ac")
                : rules.time("tatkal.open_time.nonac");
        return journeyDate.minusDays(rules.integer("tatkal.open_days_before")).atTime(t);
    }

    /**
     * @param now                 current time from the DB clock (Asia/Kolkata wall time)
     * @param classCode           one of {@link RailClasses#ALL}
     * @param quota               GENERAL or TATKAL
     * @param departureFromOrigin scheduled departure from the origin; its date is the journey date
     */
    public Result evaluate(LocalDateTime now, String classCode, Quota quota, LocalDateTime departureFromOrigin) {
        if (now == null || quota == null || departureFromOrigin == null) {
            throw new IllegalArgumentException("now, quota and departureFromOrigin are required");
        }
        RailClasses.require(classCode);
        if (!RailClasses.offered(classCode, quota)) {
            return new Result(State.NOT_OFFERED, null, null);
        }
        LocalDateTime opens = opensAt(classCode, quota, departureFromOrigin.toLocalDate());
        LocalDateTime closes = closesAt(departureFromOrigin);
        State s;
        if (!now.isBefore(closes)) {
            s = State.CLOSED;
        } else if (now.isBefore(opens)) {
            s = closes.isAfter(opens) ? State.NOT_YET_OPEN : State.CLOSED;
        } else {
            s = State.OPEN;
        }
        return new Result(s, opens, closes);
    }

    /**
     * Same as {@link #evaluate}, plus the demo override (Master Prompt 7.2): while an admin has set
     * tatkal_demo_override for the run, a Tatkal request that is only NOT_YET_OPEN is treated as OPEN.
     * The override changes only the opening; chart-time closing and 1A NOT_OFFERED still apply.
     */
    public Result evaluateWithDemoOverride(LocalDateTime now, String classCode, Quota quota,
                                           LocalDateTime departureFromOrigin, boolean overrideActive) {
        Result r = evaluate(now, classCode, quota, departureFromOrigin);
        if (overrideActive && quota == Quota.TATKAL && r.state() == State.NOT_YET_OPEN) {
            return new Result(State.OPEN, r.opensAt(), r.closesAt());
        }
        return r;
    }
}
