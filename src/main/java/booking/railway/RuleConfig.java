package booking.railway;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Immutable snapshot of the config_rules table (key -> value text).
 * The rule classes (BookingWindow, RefundCalculator, FareCalculator, BookingValidator) read every
 * business number from here; nothing is hard-coded and a missing or malformed key is an error, never
 * a silent default. The only database access is the static {@link #load(Connection)} helper; the
 * accessors are pure.
 */
public final class RuleConfig {

    /** The 54 keys that sql/adds_generate.sql (plus sql/adds_gst_base.sql) puts into config_rules. */
    public static final Set<String> REQUIRED_KEYS = Collections.unmodifiableSet(new TreeSet<>(List.of(
            "arp.days", "arp.open_time", "chart.hours_before_departure", "classes.ac",
            "fare.gst_base", "fare.gst_pct.ac",
            "fare.per_km.1A", "fare.per_km.2A", "fare.per_km.2S", "fare.per_km.3A",
            "fare.per_km.3E", "fare.per_km.CC", "fare.per_km.SL",
            "fare.reservation_charge.1A", "fare.reservation_charge.2A", "fare.reservation_charge.2S",
            "fare.reservation_charge.3A", "fare.reservation_charge.3E", "fare.reservation_charge.CC",
            "fare.reservation_charge.SL",
            "general.max_passengers", "general.monthly_tickets", "general.monthly_tickets_aadhaar",
            "refund.flat.1A", "refund.flat.2A", "refund.flat.2S", "refund.flat.3A",
            "refund.flat.3E", "refund.flat.CC", "refund.flat.SL",
            "refund.flat_until_hours", "refund.none_below_hours", "refund.pct.24_8", "refund.pct.72_24",
            "refund.tatkal",
            "tatkal.charge_max.2A", "tatkal.charge_max.2S", "tatkal.charge_max.3A",
            "tatkal.charge_max.3E", "tatkal.charge_max.CC", "tatkal.charge_max.SL",
            "tatkal.charge_min.2A", "tatkal.charge_min.2S", "tatkal.charge_min.3A",
            "tatkal.charge_min.3E", "tatkal.charge_min.CC", "tatkal.charge_min.SL",
            "tatkal.charge_pct.2S", "tatkal.charge_pct.default", "tatkal.max_passengers",
            "tatkal.open_days_before", "tatkal.open_time.ac", "tatkal.open_time.nonac", "tatkal.share")));

    private final Map<String, String> values;

    public RuleConfig(Map<String, String> values) {
        if (values == null) {
            throw new IllegalArgumentException("values must not be null");
        }
        this.values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    /** Reads every row of config_rules with one SELECT. The caller owns (and closes) the connection. */
    public static RuleConfig load(Connection c) throws SQLException {
        Map<String, String> m = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT key, value FROM config_rules ORDER BY key");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                m.put(rs.getString(1), rs.getString(2));
            }
        }
        return new RuleConfig(m);
    }

    /** Keys from REQUIRED_KEYS that are absent; empty means the config is complete. */
    public Set<String> missingKeys() {
        Set<String> missing = new TreeSet<>(REQUIRED_KEYS);
        missing.removeAll(values.keySet());
        return missing;
    }

    /** Throws if any required key is absent. */
    public RuleConfig requireComplete() {
        Set<String> missing = missingKeys();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("config_rules is missing keys: " + missing);
        }
        return this;
    }

    public Map<String, String> asMap() {
        return values;
    }

    public int size() {
        return values.size();
    }

    public String text(String key) {
        String v = values.get(key);
        if (v == null) {
            throw new IllegalStateException("config_rules key missing: " + key);
        }
        return v.trim();
    }

    public BigDecimal decimal(String key) {
        String v = text(key);
        try {
            return new BigDecimal(v);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("config_rules key " + key + " is not a number: " + v, e);
        }
    }

    public int integer(String key) {
        String v = text(key);
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("config_rules key " + key + " is not an integer: " + v, e);
        }
    }

    /** Time of day in HH:mm (IST wall-clock time). */
    public LocalTime time(String key) {
        String v = text(key);
        try {
            return LocalTime.parse(v);
        } catch (DateTimeParseException e) {
            throw new IllegalStateException("config_rules key " + key + " is not a time HH:mm: " + v, e);
        }
    }

    /** Comma-separated list, entries trimmed, empty entries rejected. */
    public Set<String> list(String key) {
        String v = text(key);
        Set<String> out = new TreeSet<>();
        for (String part : Arrays.asList(v.split(","))) {
            String p = part.trim();
            if (p.isEmpty()) {
                throw new IllegalStateException("config_rules key " + key + " has an empty list entry: " + v);
            }
            out.add(p);
        }
        return Collections.unmodifiableSet(out);
    }
}
