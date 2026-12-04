package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.time.LocalDateTime;

import booking.railway.BookingWindow.Result;
import booking.railway.BookingWindow.State;
import org.junit.jupiter.api.Test;

/** R10: booking window rules with injected timestamps (no database, no Java clock). */
class BookingWindowTest {

    private final BookingWindow w = new BookingWindow(TestRules.config());

    /** Journey date 20 Dec 2026, departure from origin 22:00, so chart time is 18:00 on the journey day. */
    private static final LocalDate J = LocalDate.of(2026, 12, 20);
    private static final LocalDateTime DEP = J.atTime(22, 0);

    private static LocalDateTime at(LocalDate d, int h, int m, int s) {
        return d.atTime(h, m, s);
    }

    private State tatkal(String cls, LocalDateTime now) {
        return w.evaluate(now, cls, Quota.TATKAL, DEP).state();
    }

    private State general(String cls, LocalDateTime now) {
        return w.evaluate(now, cls, Quota.GENERAL, DEP).state();
    }

    // ---- Tatkal opening: AC 10:00, non-AC 11:00, one day before the journey date ----

    @Test
    void acTatkalOpensAt1000DayBefore() {
        for (String cls : new String[] {"2A", "3A", "CC", "3E"}) {
            assertEquals(State.NOT_YET_OPEN, tatkal(cls, at(J.minusDays(1), 9, 59, 59)), cls);
            assertEquals(State.OPEN, tatkal(cls, at(J.minusDays(1), 10, 0, 0)), cls);
        }
    }

    @Test
    void nonAcTatkalOpensAt1100DayBefore() {
        for (String cls : new String[] {"SL", "2S"}) {
            assertEquals(State.NOT_YET_OPEN, tatkal(cls, at(J.minusDays(1), 10, 0, 0)), cls);
            assertEquals(State.NOT_YET_OPEN, tatkal(cls, at(J.minusDays(1), 10, 59, 59)), cls);
            assertEquals(State.OPEN, tatkal(cls, at(J.minusDays(1), 11, 0, 0)), cls);
        }
    }

    @Test
    void tatkalNotOpenTwoDaysBefore() {
        assertEquals(State.NOT_YET_OPEN, tatkal("3A", at(J.minusDays(2), 10, 0, 0)));
        assertEquals(State.NOT_YET_OPEN, tatkal("SL", at(J.minusDays(2), 11, 0, 0)));
        assertEquals(State.NOT_YET_OPEN, tatkal("SL", at(J.minusDays(2), 23, 59, 59)));
    }

    @Test
    void tatkalOpensAtReportsExactInstant() {
        Result r = w.evaluate(at(J.minusDays(5), 0, 0, 0), "SL", Quota.TATKAL, DEP);
        assertEquals(J.minusDays(1).atTime(11, 0), r.opensAt());
        assertEquals(J.atTime(18, 0), r.closesAt());
    }

    // ---- Journey day: open until chart time, then closed, no new opening ----

    @Test
    void tatkalStillOpenOnJourneyDayUntilChartTime() {
        assertEquals(State.OPEN, tatkal("3A", at(J, 0, 0, 0)));
        assertEquals(State.OPEN, tatkal("3A", at(J, 10, 0, 0)));
        assertEquals(State.OPEN, tatkal("SL", at(J, 17, 59, 59)));
    }

    @Test
    void tatkalClosedAtAndAfterChartTime() {
        assertEquals(State.CLOSED, tatkal("3A", at(J, 18, 0, 0)));
        assertEquals(State.CLOSED, tatkal("SL", at(J, 18, 0, 0)));
        assertEquals(State.CLOSED, tatkal("SL", at(J, 23, 59, 59)));
        assertEquals(State.CLOSED, tatkal("SL", at(J.plusDays(1), 11, 0, 0)));
    }

    @Test
    void noNewOpeningOnJourneyDayWhenChartFallsTheEveningBefore() {
        // Departure 01:30 on the journey day -> chart 21:30 the day before.
        LocalDateTime earlyDep = J.atTime(1, 30);
        assertEquals(State.OPEN, w.evaluate(at(J.minusDays(1), 21, 29, 59), "3A", Quota.TATKAL, earlyDep).state());
        assertEquals(State.CLOSED, w.evaluate(at(J.minusDays(1), 21, 30, 0), "3A", Quota.TATKAL, earlyDep).state());
        // 10:00 / 11:00 on the journey day must NOT reopen the window.
        assertEquals(State.CLOSED, w.evaluate(at(J, 0, 30, 0), "3A", Quota.TATKAL, earlyDep).state());
        assertEquals(State.CLOSED, w.evaluate(at(J, 10, 0, 0), "3A", Quota.TATKAL, earlyDep).state());
        assertEquals(State.CLOSED, w.evaluate(at(J, 11, 0, 0), "SL", Quota.TATKAL, earlyDep).state());
    }

    @Test
    void windowThatClosesBeforeItOpensNeverOpens() {
        // Hypothetical chart lead time of 40 h: chart is before the Tatkal opening, so Tatkal never opens.
        BookingWindow longChart = new BookingWindow(TestRules.with("chart.hours_before_departure", "40"));
        Result before = longChart.evaluate(at(J.minusDays(3), 0, 0, 0), "SL", Quota.TATKAL, DEP);
        assertEquals(State.CLOSED, before.state());
        assertEquals(State.CLOSED, longChart.evaluate(at(J.minusDays(1), 11, 0, 0), "SL", Quota.TATKAL, DEP).state());
    }

    // ---- Same closing instant for General and Tatkal ----

    @Test
    void generalAndTatkalCloseAtTheSameInstant() {
        Result g = w.evaluate(at(J, 12, 0, 0), "3A", Quota.GENERAL, DEP);
        Result t = w.evaluate(at(J, 12, 0, 0), "3A", Quota.TATKAL, DEP);
        assertEquals(g.closesAt(), t.closesAt());
        assertEquals(J.atTime(18, 0), g.closesAt());
        assertEquals(State.OPEN, general("3A", at(J, 17, 59, 59)));
        assertEquals(State.CLOSED, general("3A", at(J, 18, 0, 0)));
    }

    // ---- General (ARP) opening: 60 days before, journey date excluded, 08:00 ----

    @Test
    void generalOpensAt0800SixtyDaysBefore() {
        LocalDate opening = J.minusDays(60);
        assertEquals(LocalDate.of(2026, 10, 21), opening);
        assertEquals(State.NOT_YET_OPEN, general("SL", at(opening, 7, 59, 59)));
        assertEquals(State.OPEN, general("SL", at(opening, 8, 0, 0)));
        assertEquals(State.NOT_YET_OPEN, general("SL", at(J.minusDays(61), 8, 0, 0)));
        assertEquals(State.OPEN, general("SL", at(J.minusDays(1), 23, 0, 0)));
    }

    // ---- 1A: General only ----

    @Test
    void firstAcHasNoTatkal() {
        Result r = w.evaluate(at(J.minusDays(1), 10, 0, 0), "1A", Quota.TATKAL, DEP);
        assertEquals(State.NOT_OFFERED, r.state());
        assertFalse(r.isOpen());
        assertNull(r.opensAt());
        assertThrows(IllegalArgumentException.class, () -> w.opensAt("1A", Quota.TATKAL, J));
        assertEquals(State.OPEN, general("1A", at(J.minusDays(1), 10, 0, 0)));
    }

    @Test
    void unknownClassAndNullInputsRejected() {
        assertThrows(IllegalArgumentException.class, () -> w.evaluate(at(J, 0, 0, 0), "EC", Quota.GENERAL, DEP));
        assertThrows(IllegalArgumentException.class, () -> w.evaluate(at(J, 0, 0, 0), null, Quota.GENERAL, DEP));
        assertThrows(IllegalArgumentException.class, () -> w.evaluate(null, "SL", Quota.GENERAL, DEP));
        assertThrows(IllegalArgumentException.class, () -> w.evaluate(at(J, 0, 0, 0), "SL", null, DEP));
        assertThrows(IllegalArgumentException.class, () -> w.evaluate(at(J, 0, 0, 0), "SL", Quota.GENERAL, null));
    }

    @Test
    void rulesComeFromConfigNotCode() {
        BookingWindow later = new BookingWindow(TestRules.with("tatkal.open_time.ac", "10:30"));
        assertEquals(State.NOT_YET_OPEN, later.evaluate(at(J.minusDays(1), 10, 0, 0), "3A", Quota.TATKAL, DEP).state());
        assertTrue(later.evaluate(at(J.minusDays(1), 10, 30, 0), "3A", Quota.TATKAL, DEP).isOpen());
        BookingWindow missing = new BookingWindow(TestRules.with("chart.hours_before_departure", null));
        assertThrows(IllegalStateException.class, () -> missing.evaluate(at(J, 0, 0, 0), "SL", Quota.GENERAL, DEP));
    }

    @Test
    void demoOverrideOpensTatkalEarlyButNeverPastChartOrFor1A() {
        LocalDateTime early = at(J.minusDays(5), 9, 0, 0);
        assertEquals(State.NOT_YET_OPEN, w.evaluateWithDemoOverride(early, "SL", Quota.TATKAL, DEP, false).state());
        assertEquals(State.OPEN, w.evaluateWithDemoOverride(early, "SL", Quota.TATKAL, DEP, true).state());
        assertEquals(State.CLOSED, w.evaluateWithDemoOverride(at(J, 18, 0, 0), "SL", Quota.TATKAL, DEP, true).state());
        assertEquals(State.NOT_OFFERED, w.evaluateWithDemoOverride(early, "1A", Quota.TATKAL, DEP, true).state());
        // General is not affected by the Tatkal override.
        assertEquals(State.NOT_YET_OPEN,
                w.evaluateWithDemoOverride(at(J.minusDays(70), 9, 0, 0), "SL", Quota.GENERAL, DEP, true).state());
    }

    @Test
    void quotaParseIsStrict() {
        assertEquals(Quota.TATKAL, Quota.parse("TATKAL"));
        assertThrows(IllegalArgumentException.class, () -> Quota.parse("tatkal"));
        assertThrows(IllegalArgumentException.class, () -> Quota.parse("LADIES"));
    }
}
