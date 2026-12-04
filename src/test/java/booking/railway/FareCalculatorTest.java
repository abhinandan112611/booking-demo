package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;

import booking.railway.FareCalculator.Fare;
import org.junit.jupiter.api.Test;

/** Demo fare formula: rounding, Tatkal bounds, GST on base + Tatkal for AC classes (no database). */
class FareCalculatorTest {

    private final FareCalculator calc = new FareCalculator(TestRules.config());

    private static void assertFare(String base, String tatkal, String gst, String total, Fare f) {
        assertEquals(new BigDecimal(base), f.baseFare(), "base");
        assertEquals(new BigDecimal(tatkal), f.tatkalCharge(), "tatkal");
        assertEquals(new BigDecimal(gst), f.gst(), "gst");
        assertEquals(new BigDecimal(total), f.total(), "total");
    }

    @Test
    void sleeperGeneralHasNoGst() {
        // 500 x 0.60 = 300 + 20
        assertFare("320.00", "0.00", "0.00", "320.00", calc.perPassenger("SL", Quota.GENERAL, 500));
    }

    @Test
    void sleeperTatkalRaisedToMinimum() {
        // 30% of 320 = 96 -> min 100
        assertFare("320.00", "100.00", "0.00", "420.00", calc.perPassenger("SL", Quota.TATKAL, 500));
    }

    @Test
    void acGeneralAddsFivePercentGstOnBase() {
        // 1000 x 1.60 = 1600 + 40 = 1640 ; GST 5% = 82.00
        assertFare("1640.00", "0.00", "82.00", "1722.00", calc.perPassenger("3A", Quota.GENERAL, 1000));
    }

    @Test
    void acTatkalCappedAtMaximumAndGstOnBasePlusTatkal() {
        // Tatkal 30% of 1640 = 492 -> max 400 ; GST 5% of 2040 = 102.00
        assertFare("1640.00", "400.00", "102.00", "2142.00", calc.perPassenger("3A", Quota.TATKAL, 1000));
    }

    @Test
    void baseFareRoundsHalfUpToWholeRupees() {
        // 2S: 10 x 0.45 = 4.5 -> 5 (HALF_EVEN would give 4) ; + 15
        assertFare("20.00", "0.00", "0.00", "20.00", calc.perPassenger("2S", Quota.GENERAL, 10));
        // 1A: 7 x 3.80 = 26.6 -> 27 ; + 60 ; GST 5% of 87 = 4.35
        assertFare("87.00", "0.00", "4.35", "91.35", calc.perPassenger("1A", Quota.GENERAL, 7));
    }

    @Test
    void tatkalChargeRoundsHalfUpToWholeRupees() {
        // 2S: 244 x 0.45 = 109.8 -> 110 + 15 = 125 ; 10% = 12.5 -> 13 (inside 10..15)
        assertFare("125.00", "13.00", "0.00", "138.00", calc.perPassenger("2S", Quota.TATKAL, 244));
        // CC: 373 x 1.30 = 484.9 -> 485 + 40 = 525 ; 30% = 157.5 -> 158 (inside 125..225) ; GST 5% of 683 = 34.15
        assertFare("525.00", "158.00", "34.15", "717.15", calc.perPassenger("CC", Quota.TATKAL, 373));
    }

    @Test
    void gstRoundsHalfUpToPaise() {
        // Hypothetical GST 4.5%: 3A 403 km -> 644.8 -> 645 + 40 = 685 ; 685 x 0.045 = 30.825 -> 30.83 (HALF_EVEN: 30.82)
        FareCalculator c = new FareCalculator(TestRules.with("fare.gst_pct.ac", "0.045"));
        assertFare("685.00", "0.00", "30.83", "715.83", c.perPassenger("3A", Quota.GENERAL, 403));
    }

    @Test
    void everyTatkalChargeStaysInsideItsBounds() {
        String[][] bounds = {{"SL", "100", "200"}, {"3A", "300", "400"}, {"3E", "300", "400"},
                {"2A", "400", "500"}, {"CC", "125", "225"}, {"2S", "10", "15"}};
        for (String[] b : bounds) {
            for (int km : new int[] {1, 50, 200, 700, 1500, 3000}) {
                BigDecimal t = calc.perPassenger(b[0], Quota.TATKAL, km).tatkalCharge();
                String msg = b[0] + " " + km + " km -> " + t;
                assertEquals(true, t.compareTo(new BigDecimal(b[1])) >= 0, msg);
                assertEquals(true, t.compareTo(new BigDecimal(b[2])) <= 0, msg);
                assertEquals(0, t.stripTrailingZeros().scale() <= 0 ? 0 : 1, "whole rupees: " + msg);
            }
        }
    }

    @Test
    void gstOnlyForAcClasses() {
        for (String cls : new String[] {"SL", "2S"}) {
            assertEquals(new BigDecimal("0.00"), calc.perPassenger(cls, Quota.GENERAL, 800).gst(), cls);
            assertEquals(new BigDecimal("0.00"), calc.perPassenger(cls, Quota.TATKAL, 800).gst(), cls);
        }
        for (String cls : new String[] {"1A", "2A", "3A", "3E", "CC"}) {
            assertEquals(1, calc.perPassenger(cls, Quota.GENERAL, 800).gst().signum(), cls);
        }
    }

    @Test
    void timesMultipliesEveryComponent() {
        Fare four = calc.perPassenger("3A", Quota.TATKAL, 1000).times(4);
        assertFare("6560.00", "1600.00", "408.00", "8568.00", four);
        assertThrows(IllegalArgumentException.class, () -> calc.perPassenger("SL", Quota.GENERAL, 100).times(0));
    }

    @Test
    void invalidInputsRejected() {
        assertThrows(IllegalArgumentException.class, () -> calc.perPassenger("1A", Quota.TATKAL, 500));
        assertThrows(IllegalArgumentException.class, () -> calc.perPassenger("EC", Quota.GENERAL, 500));
        assertThrows(IllegalArgumentException.class, () -> calc.perPassenger("SL", null, 500));
        assertThrows(IllegalArgumentException.class, () -> calc.perPassenger("SL", Quota.GENERAL, 0));
        assertThrows(IllegalArgumentException.class, () -> calc.perPassenger("SL", Quota.GENERAL, -5));
    }

    @Test
    void unsupportedGstBaseOrMissingRateIsAnError() {
        FareCalculator other = new FareCalculator(TestRules.with("fare.gst_base", "base_only"));
        assertThrows(IllegalStateException.class, () -> other.perPassenger("3A", Quota.GENERAL, 100));
        FareCalculator missing = new FareCalculator(TestRules.with("fare.per_km.SL", null));
        assertThrows(IllegalStateException.class, () -> missing.perPassenger("SL", Quota.GENERAL, 100));
    }
}
