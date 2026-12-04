package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalTime;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

/**
 * RuleConfig tests. The database tests only READ addsdb_test (connection set read-only); credentials come
 * from DB_USER / DB_PASSWORD and are never printed. The other tests are pure.
 */
class RuleConfigTest {

    private static final String TEST_DB_URL = "jdbc:postgresql://localhost:5432/addsdb_test";

    private static Connection connectTestDb() throws Exception {
        String user = System.getenv("DB_USER");
        String password = System.getenv("DB_PASSWORD");
        assertNotNull(user, "DB_USER environment variable must be set");
        assertNotNull(password, "DB_PASSWORD environment variable must be set");
        Connection c = DriverManager.getConnection(TEST_DB_URL, user, password);
        c.setReadOnly(true);
        return c;
    }

    @Test
    void requiredKeysAre54() {
        assertEquals(54, RuleConfig.REQUIRED_KEYS.size());
    }

    @Test
    void loadsExactly54KeysFromAddsdbTest() throws Exception {
        try (Connection c = connectTestDb()) {
            RuleConfig rc = RuleConfig.load(c);
            assertEquals(54, rc.size(), "config_rules row count");
            assertEquals(RuleConfig.REQUIRED_KEYS, rc.asMap().keySet(), "config_rules keys");
            assertTrue(rc.missingKeys().isEmpty());
            rc.requireComplete();
        }
    }

    @Test
    void databaseValuesEqualTheTestFixture() throws Exception {
        try (Connection c = connectTestDb()) {
            RuleConfig rc = RuleConfig.load(c);
            assertEquals(new TreeMap<>(TestRules.values()), new TreeMap<>(rc.asMap()),
                    "TestRules fixture must match config_rules in addsdb_test");
        }
    }

    @Test
    void needsVerifySplitIs38True16False() throws Exception {
        try (Connection c = connectTestDb();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT count(*) FILTER (WHERE needs_verify), count(*) FILTER (WHERE NOT needs_verify) FROM config_rules");
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next());
            assertEquals(38, rs.getInt(1), "needs_verify = true");
            assertEquals(16, rs.getInt(2), "needs_verify = false");
        }
    }

    @Test
    void fareGstBaseIsDemoAssumptionBasePlusTatkal() throws Exception {
        try (Connection c = connectTestDb();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT value, needs_verify FROM config_rules WHERE key = 'fare.gst_base'");
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next());
            assertEquals("base_plus_tatkal", rs.getString(1));
            assertEquals(false, rs.getBoolean(2));
        }
    }

    @Test
    void typedAccessorsParseTheFixture() {
        RuleConfig rc = TestRules.config();
        assertEquals(60, rc.integer("arp.days"));
        assertEquals(LocalTime.of(8, 0), rc.time("arp.open_time"));
        assertEquals(LocalTime.of(10, 0), rc.time("tatkal.open_time.ac"));
        assertEquals(new BigDecimal("0.05"), rc.decimal("fare.gst_pct.ac"));
        assertEquals(Set.of("1A", "2A", "3A", "3E", "CC"), rc.list("classes.ac"));
        assertEquals("base_plus_tatkal", rc.text("fare.gst_base"));
    }

    @Test
    void missingKeyIsAnErrorNotADefault() {
        RuleConfig rc = TestRules.with("arp.days", null);
        assertEquals(Set.of("arp.days"), rc.missingKeys());
        assertThrows(IllegalStateException.class, rc::requireComplete);
        assertThrows(IllegalStateException.class, () -> rc.integer("arp.days"));
    }

    @Test
    void malformedValuesAreErrors() {
        assertThrows(IllegalStateException.class, () -> TestRules.with("arp.days", "sixty").integer("arp.days"));
        assertThrows(IllegalStateException.class, () -> TestRules.with("fare.gst_pct.ac", "5%").decimal("fare.gst_pct.ac"));
        assertThrows(IllegalStateException.class, () -> TestRules.with("arp.open_time", "8am").time("arp.open_time"));
        assertThrows(IllegalStateException.class, () -> TestRules.with("classes.ac", "1A,,2A").list("classes.ac"));
    }

    @Test
    void snapshotIsImmutable() {
        RuleConfig rc = TestRules.config();
        assertThrows(UnsupportedOperationException.class, () -> rc.asMap().put("x", "y"));
    }
}
