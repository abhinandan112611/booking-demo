package booking.railway;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Demo fare formula (Master Prompt 7.2, 7.3). NOT an official fare. Pure function; every rate comes from
 * config_rules.
 *
 * <ul>
 *   <li>base fare = round_half_up(distance_km x fare.per_km.&lt;class&gt;) + fare.reservation_charge.&lt;class&gt;,
 *       whole rupees</li>
 *   <li>Tatkal charge (TATKAL only) = round_half_up(base x tatkal.charge_pct.2S for 2S, else
 *       tatkal.charge_pct.default), whole rupees, then bounded to [tatkal.charge_min.&lt;class&gt;,
 *       tatkal.charge_max.&lt;class&gt;]. 1A has no Tatkal.</li>
 *   <li>GST for classes in classes.ac = (base + Tatkal charge) x fare.gst_pct.ac, rounded HALF_UP to 2 decimals
 *       (fare.gst_base = base_plus_tatkal, a demo assumption; any other value is rejected). Non-AC: 0.</li>
 *   <li>total = base + Tatkal charge + GST, per passenger.</li>
 * </ul>
 * All amounts are returned with scale 2.
 */
public final class FareCalculator {

    /** Per-passenger fare breakdown, as shown on the review and ticket pages. */
    public record Fare(BigDecimal baseFare, BigDecimal tatkalCharge, BigDecimal gst, BigDecimal total) {

        /** The same breakdown multiplied by the number of passengers in the reservation. */
        public Fare times(int passengers) {
            if (passengers < 1) {
                throw new IllegalArgumentException("passengers must be >= 1: " + passengers);
            }
            BigDecimal n = BigDecimal.valueOf(passengers);
            return new Fare(baseFare.multiply(n), tatkalCharge.multiply(n), gst.multiply(n), total.multiply(n));
        }
    }

    private final RuleConfig rules;

    public FareCalculator(RuleConfig rules) {
        if (rules == null) {
            throw new IllegalArgumentException("rules must not be null");
        }
        this.rules = rules;
    }

    public Fare perPassenger(String classCode, Quota quota, int distanceKm) {
        RailClasses.require(classCode);
        if (quota == null) {
            throw new IllegalArgumentException("quota is required");
        }
        if (!RailClasses.offered(classCode, quota)) {
            throw new IllegalArgumentException("Tatkal is not offered for class " + classCode);
        }
        if (distanceKm <= 0) {
            throw new IllegalArgumentException("distanceKm must be > 0: " + distanceKm);
        }

        BigDecimal distancePart = BigDecimal.valueOf(distanceKm)
                .multiply(rules.decimal("fare.per_km." + classCode))
                .setScale(0, RoundingMode.HALF_UP);
        BigDecimal reservationCharge = rules.decimal("fare.reservation_charge." + classCode)
                .setScale(0, RoundingMode.HALF_UP);
        BigDecimal base = distancePart.add(reservationCharge);

        BigDecimal tatkal = BigDecimal.ZERO;
        if (quota == Quota.TATKAL) {
            String pctKey = "2S".equals(classCode) ? "tatkal.charge_pct.2S" : "tatkal.charge_pct.default";
            BigDecimal raw = base.multiply(rules.decimal(pctKey)).setScale(0, RoundingMode.HALF_UP);
            BigDecimal min = rules.decimal("tatkal.charge_min." + classCode);
            BigDecimal max = rules.decimal("tatkal.charge_max." + classCode);
            if (min.compareTo(max) > 0) {
                throw new IllegalStateException("tatkal.charge_min." + classCode + " is above tatkal.charge_max." + classCode);
            }
            tatkal = raw.max(min).min(max);
        }

        BigDecimal gst = BigDecimal.ZERO;
        if (RailClasses.isAc(rules, classCode)) {
            String gstBase = rules.text("fare.gst_base");
            if (!"base_plus_tatkal".equals(gstBase)) {
                throw new IllegalStateException("unsupported fare.gst_base: " + gstBase);
            }
            gst = base.add(tatkal).multiply(rules.decimal("fare.gst_pct.ac")).setScale(2, RoundingMode.HALF_UP);
        }

        BigDecimal b = base.setScale(2);
        BigDecimal t = tatkal.setScale(2);
        BigDecimal g = gst.setScale(2);
        return new Fare(b, t, g, b.add(t).add(g));
    }
}
