package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import booking.railway.RefundCalculator.Refund;
import booking.railway.RefundCalculator.Slab;
import org.junit.jupiter.api.Test;

/** R19: refund slabs, boundaries and Tatkal no-refund (no database). */
class RefundCalculatorTest {

    private final RefundCalculator calc = new RefundCalculator(TestRules.config());
    private static final LocalDateTime DEP = LocalDateTime.of(2026, 12, 20, 22, 0);

    private Refund general(String cls, String fare, LocalDateTime cancelAt) {
        return calc.compute(cls, Quota.GENERAL, new BigDecimal(fare), DEP, cancelAt);
    }

    private static BigDecimal m(String s) {
        return new BigDecimal(s);
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(m(expected), actual);
    }

    // ---- more than 72 h: flat clerkage ----

    @Test
    void moreThan72HoursDeductsFlatClerkagePerClass() {
        LocalDateTime t = DEP.minusHours(72).minusSeconds(1);
        String[][] cases = {{"SL", "120"}, {"3A", "180"}, {"3E", "180"}, {"CC", "180"}, {"2A", "200"}, {"1A", "240"}, {"2S", "60"}};
        for (String[] c : cases) {
            Refund r = general(c[0], "1000.00", t);
            assertEquals(Slab.FLAT, r.slab(), c[0]);
            assertMoney(c[1] + ".00", r.deduction());
            assertMoney(m("1000.00").subtract(m(c[1])).toPlainString(), r.refund());
        }
    }

    // ---- 72 h .. 24 h: 25%, not less than flat ----

    @Test
    void exactly72HoursIsInThe25PercentSlab() {
        Refund r = general("SL", "1000.00", DEP.minusHours(72));
        assertEquals(Slab.PCT_72_24, r.slab());
        assertMoney("250.00", r.deduction());
        assertMoney("750.00", r.refund());
    }

    @Test
    void exactly24HoursIsStillInThe25PercentSlab() {
        Refund r = general("SL", "1000.00", DEP.minusHours(24));
        assertEquals(Slab.PCT_72_24, r.slab());
        assertMoney("250.00", r.deduction());
    }

    @Test
    void twentyFivePercentNeverBelowFlat() {
        // 25% of 400 = 100 < SL flat 120 -> 120 deducted
        Refund r = general("SL", "400.00", DEP.minusHours(48));
        assertMoney("120.00", r.deduction());
        assertMoney("280.00", r.refund());
    }

    // ---- 24 h .. 8 h: 50%, not less than flat ----

    @Test
    void justUnder24HoursIsInThe50PercentSlab() {
        Refund r = general("3A", "1500.00", DEP.minusHours(24).plusSeconds(1));
        assertEquals(Slab.PCT_24_8, r.slab());
        assertMoney("750.00", r.deduction());
        assertMoney("750.00", r.refund());
    }

    @Test
    void exactly8HoursIsInThe50PercentSlab() {
        Refund r = general("3A", "1500.00", DEP.minusHours(8));
        assertEquals(Slab.PCT_24_8, r.slab());
        assertMoney("750.00", r.refund());
    }

    @Test
    void fiftyPercentNeverBelowFlat() {
        // 50% of 300 = 150 < 2A flat 200 -> 200 deducted
        Refund r = general("2A", "300.00", DEP.minusHours(10));
        assertMoney("200.00", r.deduction());
        assertMoney("100.00", r.refund());
    }

    @Test
    void percentageRoundsHalfUpToPaise() {
        // 25% of 1234.57 = 308.6425 -> 308.64 ; 50% of 1234.57 = 617.285 -> 617.29
        assertMoney("308.64", general("3A", "1234.57", DEP.minusHours(30)).deduction());
        assertMoney("617.29", general("3A", "1234.57", DEP.minusHours(12)).deduction());
        assertMoney("617.28", general("3A", "1234.57", DEP.minusHours(12)).refund());
    }

    // ---- less than 8 h and after departure: nothing ----

    @Test
    void lessThan8HoursRefundsNothing() {
        Refund r = general("SL", "1000.00", DEP.minusHours(8).plusSeconds(1));
        assertEquals(Slab.NO_REFUND, r.slab());
        assertMoney("1000.00", r.deduction());
        assertMoney("0.00", r.refund());
    }

    @Test
    void afterDepartureRefundsNothing() {
        assertMoney("0.00", general("SL", "1000.00", DEP.plusMinutes(5)).refund());
        assertEquals(Slab.NO_REFUND, general("SL", "1000.00", DEP).slab());
    }

    // ---- flat larger than the fare: never a negative refund ----

    @Test
    void refundNeverNegative() {
        Refund r = general("1A", "100.00", DEP.minusDays(10));
        assertMoney("100.00", r.deduction());
        assertMoney("0.00", r.refund());
    }

    // ---- Tatkal: no refund ----

    @Test
    void confirmedTatkalRefundsNothingAtAnyTime() {
        LocalDateTime[] times = {DEP.minusDays(1), DEP.minusHours(30), DEP.minusHours(10), DEP.minusHours(1)};
        for (LocalDateTime t : times) {
            Refund r = calc.compute("3A", Quota.TATKAL, m("2100.00"), DEP, t);
            assertEquals(Slab.TATKAL, r.slab());
            assertMoney("0.00", r.refund());
            assertMoney("2100.00", r.deduction());
        }
    }

    // ---- inputs and config ----

    @Test
    void badInputsRejected() {
        assertThrows(IllegalArgumentException.class, () -> general("EC", "100", DEP.minusDays(5)));
        assertThrows(IllegalArgumentException.class, () -> general("SL", "-1", DEP.minusDays(5)));
        assertThrows(IllegalArgumentException.class, () -> calc.compute("SL", null, m("1"), DEP, DEP));
        assertThrows(IllegalArgumentException.class, () -> calc.compute("SL", Quota.GENERAL, null, DEP, DEP));
        assertThrows(IllegalArgumentException.class, () -> calc.compute("SL", Quota.GENERAL, m("1"), null, DEP));
        assertThrows(IllegalArgumentException.class, () -> calc.compute("SL", Quota.GENERAL, m("1"), DEP, null));
    }

    @Test
    void slabValuesComeFromConfig() {
        RefundCalculator c = new RefundCalculator(TestRules.with("refund.flat.SL", "150"));
        assertMoney("150.00", c.compute("SL", Quota.GENERAL, m("1000"), DEP, DEP.minusDays(5)).deduction());
        RefundCalculator missing = new RefundCalculator(TestRules.with("refund.pct.24_8", null));
        assertThrows(IllegalStateException.class,
                () -> missing.compute("SL", Quota.GENERAL, m("1000"), DEP, DEP.minusHours(10)));
    }
}
