package booking.railway;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;

/**
 * Refund for cancelling ONE confirmed passenger berth (Master Prompt 7.4; scenario R19). Pure function:
 * the caller passes the cancel time (DB clock, Asia/Kolkata) and the scheduled departure from the origin.
 * The refund preview and the real cancel must both call this same method.
 *
 * <p>GENERAL, by time left before departure (t):
 * <ul>
 *   <li>t &gt; refund.flat_until_hours (72 h): deduction = flat clerkage refund.flat.&lt;class&gt;</li>
 *   <li>24 h &lt;= t &lt;= 72 h: deduction = max(refund.pct.72_24 x fare, flat)</li>
 *   <li>refund.none_below_hours (8 h) &lt;= t &lt; 24 h: deduction = max(refund.pct.24_8 x fare, flat)</li>
 *   <li>t &lt; 8 h, or after departure: no refund</li>
 * </ul>
 * Boundary reading (written down in handoff/DECISIONS.md): "more than 72 h" and "less than 8 h" are strict,
 * so exactly 72 h falls in the 25% slab and exactly 8 h in the 50% slab; exactly 24 h falls in the 25% slab.
 * The 24 h boundary is fixed in code (Section 7.4 names it but config_rules has no key for it).
 *
 * <p>TATKAL: refund = refund.tatkal x fare (the value is the share refunded; 0 = nothing, the current rule).
 *
 * <p>Money: amounts in rupees with 2 decimals, percentages rounded HALF_UP to 2 decimals. The deduction never
 * exceeds the fare, so the refund is never negative.
 */
public final class RefundCalculator {

    public enum Slab { FLAT, PCT_72_24, PCT_24_8, NO_REFUND, TATKAL }

    public record Refund(Slab slab, BigDecimal fare, BigDecimal deduction, BigDecimal refund) {
    }

    private static final long BOUNDARY_24_HOURS = 24;

    private final RuleConfig rules;

    public RefundCalculator(RuleConfig rules) {
        if (rules == null) {
            throw new IllegalArgumentException("rules must not be null");
        }
        this.rules = rules;
    }

    /**
     * @param classCode           class of the berth
     * @param quota               quota the berth was booked in
     * @param farePaid            this passenger's fare (fare_share), >= 0
     * @param departureFromOrigin scheduled departure from the origin station
     * @param cancelAt            cancel time from the DB clock
     */
    public Refund compute(String classCode, Quota quota, BigDecimal farePaid,
                          LocalDateTime departureFromOrigin, LocalDateTime cancelAt) {
        RailClasses.require(classCode);
        if (quota == null || farePaid == null || departureFromOrigin == null || cancelAt == null) {
            throw new IllegalArgumentException("quota, farePaid, departureFromOrigin and cancelAt are required");
        }
        if (farePaid.signum() < 0) {
            throw new IllegalArgumentException("farePaid must not be negative: " + farePaid);
        }
        BigDecimal fare = money(farePaid);

        if (quota == Quota.TATKAL) {
            BigDecimal refund = money(fare.multiply(rules.decimal("refund.tatkal"))).min(fare);
            return new Refund(Slab.TATKAL, fare, fare.subtract(refund), refund);
        }

        long secondsLeft = Duration.between(cancelAt, departureFromOrigin).getSeconds();
        long flatUntil = rules.integer("refund.flat_until_hours") * 3600L;
        long noneBelow = rules.integer("refund.none_below_hours") * 3600L;
        long boundary24 = BOUNDARY_24_HOURS * 3600L;
        BigDecimal flat = money(rules.decimal("refund.flat." + classCode));

        Slab slab;
        BigDecimal deduction;
        if (secondsLeft > flatUntil) {
            slab = Slab.FLAT;
            deduction = flat;
        } else if (secondsLeft >= boundary24) {
            slab = Slab.PCT_72_24;
            deduction = money(fare.multiply(rules.decimal("refund.pct.72_24"))).max(flat);
        } else if (secondsLeft >= noneBelow) {
            slab = Slab.PCT_24_8;
            deduction = money(fare.multiply(rules.decimal("refund.pct.24_8"))).max(flat);
        } else {
            slab = Slab.NO_REFUND;
            deduction = fare;
        }
        deduction = deduction.min(fare);
        return new Refund(slab, fare, deduction, fare.subtract(deduction));
    }

    private static BigDecimal money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }
}
