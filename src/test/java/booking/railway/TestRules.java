package booking.railway;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Test fixture: the 54 config_rules values exactly as in addsdb / addsdb_test (1 Dec 2026).
 * RuleConfigTest checks that the database still holds exactly these keys and values, so the pure
 * rule tests below can use this map without a database.
 */
final class TestRules {

    private TestRules() {
    }

    static Map<String, String> values() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("arp.days", "60");
        m.put("arp.open_time", "08:00");
        m.put("chart.hours_before_departure", "4");
        m.put("classes.ac", "1A,2A,3A,3E,CC");
        m.put("fare.gst_base", "base_plus_tatkal");
        m.put("fare.gst_pct.ac", "0.05");
        m.put("fare.per_km.1A", "3.80");
        m.put("fare.per_km.2A", "2.30");
        m.put("fare.per_km.2S", "0.45");
        m.put("fare.per_km.3A", "1.60");
        m.put("fare.per_km.3E", "1.45");
        m.put("fare.per_km.CC", "1.30");
        m.put("fare.per_km.SL", "0.60");
        m.put("fare.reservation_charge.1A", "60");
        m.put("fare.reservation_charge.2A", "50");
        m.put("fare.reservation_charge.2S", "15");
        m.put("fare.reservation_charge.3A", "40");
        m.put("fare.reservation_charge.3E", "40");
        m.put("fare.reservation_charge.CC", "40");
        m.put("fare.reservation_charge.SL", "20");
        m.put("general.max_passengers", "6");
        m.put("general.monthly_tickets", "6");
        m.put("general.monthly_tickets_aadhaar", "12");
        m.put("refund.flat.1A", "240");
        m.put("refund.flat.2A", "200");
        m.put("refund.flat.2S", "60");
        m.put("refund.flat.3A", "180");
        m.put("refund.flat.3E", "180");
        m.put("refund.flat.CC", "180");
        m.put("refund.flat.SL", "120");
        m.put("refund.flat_until_hours", "72");
        m.put("refund.none_below_hours", "8");
        m.put("refund.pct.24_8", "0.50");
        m.put("refund.pct.72_24", "0.25");
        m.put("refund.tatkal", "0");
        m.put("tatkal.charge_max.2A", "500");
        m.put("tatkal.charge_max.2S", "15");
        m.put("tatkal.charge_max.3A", "400");
        m.put("tatkal.charge_max.3E", "400");
        m.put("tatkal.charge_max.CC", "225");
        m.put("tatkal.charge_max.SL", "200");
        m.put("tatkal.charge_min.2A", "400");
        m.put("tatkal.charge_min.2S", "10");
        m.put("tatkal.charge_min.3A", "300");
        m.put("tatkal.charge_min.3E", "300");
        m.put("tatkal.charge_min.CC", "125");
        m.put("tatkal.charge_min.SL", "100");
        m.put("tatkal.charge_pct.2S", "0.10");
        m.put("tatkal.charge_pct.default", "0.30");
        m.put("tatkal.max_passengers", "4");
        m.put("tatkal.open_days_before", "1");
        m.put("tatkal.open_time.ac", "10:00");
        m.put("tatkal.open_time.nonac", "11:00");
        m.put("tatkal.share", "0.30");
        return m;
    }

    static RuleConfig config() {
        return new RuleConfig(values()).requireComplete();
    }

    /** The fixture with one key changed (or removed when value is null). */
    static RuleConfig with(String key, String value) {
        Map<String, String> m = values();
        if (value == null) {
            m.remove(key);
        } else {
            m.put(key, value);
        }
        return new RuleConfig(m);
    }
}
