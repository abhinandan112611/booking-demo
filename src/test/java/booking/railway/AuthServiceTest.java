package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Phase 5 auth rules against addsdb_test (integration; real PostgreSQL, real BCrypt). */
class AuthServiceTest {

    private static AuthService auth;
    private static final String DEMO_PASSWORD = "adds-demo-2026";
    private static final String NEW_EMAIL = "phase5-" + UUID.randomUUID().toString().substring(0, 8) + "@adds-demo.invalid";

    @BeforeAll
    static void setUp() {
        auth = new AuthService(TestDb.dataSource(), new AuthRepository());
    }

    @AfterAll
    static void cleanUp() throws Exception {
        TestDb.exec("DELETE FROM sessions WHERE user_id IN (SELECT id FROM users WHERE email = ?)", NEW_EMAIL);
        TestDb.exec("DELETE FROM users WHERE email = ?", NEW_EMAIL);
        TestDb.exec("UPDATE users SET aadhaar_verified = false WHERE email = 'demo2@adds-demo.invalid'");
    }

    private static void assertLogin401(String email, String password) {
        ApiException e = assertThrows(ApiException.class, () -> auth.login(email, password));
        assertEquals(401, e.status());
        assertEquals("LOGIN_FAILED", e.code());
        assertEquals("Email or password is wrong.", e.getMessage());
    }

    @Test
    void loadTestUserWithNullHashGets401WithEmptyPassword() {
        assertLogin401("user00001@adds-demo.invalid", "");
    }

    @Test
    void loadTestUserWithNullHashGets401WithTheDemoPassword() {
        assertLogin401("user00001@adds-demo.invalid", DEMO_PASSWORD);
    }

    @Test
    void nullPasswordAndUnknownEmailGetTheSame401() {
        assertLogin401("user00001@adds-demo.invalid", null);
        assertLogin401("nobody@adds-demo.invalid", DEMO_PASSWORD);
        assertLogin401("", DEMO_PASSWORD);
        assertLogin401(null, null);
    }

    @Test
    void demoUserWrongAndEmptyPasswordGet401() {
        assertLogin401("demo1@adds-demo.invalid", "wrong-password");
        assertLogin401("demo1@adds-demo.invalid", "");
    }

    @Test
    void demoUserLogsInAndSessionResolves() throws Exception {
        AuthService.Session s = auth.login("demo1@adds-demo.invalid", DEMO_PASSWORD);
        assertEquals(43, s.token().length());
        assertEquals("demo1@adds-demo.invalid", s.user().email());
        // Only the SHA-256 of the token is stored, never the token.
        assertEquals(0, TestDb.count("SELECT count(*) FROM sessions WHERE token_hash = ?", s.token()));
        assertEquals(1, TestDb.count("SELECT count(*) FROM sessions WHERE token_hash = ?", AuthService.sha256(s.token())));
        assertEquals(s.user().id(), auth.requireUser(s.token()).id());
        auth.logout(s.token());
        assertThrows(ApiException.class, () -> auth.requireUser(s.token()));
    }

    @Test
    void emailIsCaseInsensitive() throws Exception {
        AuthService.Session s = auth.login("DEMO1@ADDS-DEMO.INVALID", DEMO_PASSWORD);
        assertEquals("demo1@adds-demo.invalid", s.user().email());
        auth.logout(s.token());
    }

    @Test
    void invalidOrMissingTokenIs401() {
        assertEquals(401, assertThrows(ApiException.class, () -> auth.requireUser(null)).status());
        assertEquals(401, assertThrows(ApiException.class, () -> auth.requireUser("short")).status());
        assertEquals(401, assertThrows(ApiException.class,
                () -> auth.requireUser("A".repeat(43))).status());
    }

    @Test
    void registerValidatesAndRejectsDuplicateEmail() throws Exception {
        CurrentUser u = auth.register("Phase Five", NEW_EMAIL, "9876543210", "long-enough-pw");
        assertFalse(u.aadhaarVerified());
        assertEquals(409, assertThrows(ApiException.class,
                () -> auth.register("Phase Five", NEW_EMAIL.toUpperCase(), null, "long-enough-pw")).status());
        assertEquals(400, assertThrows(ApiException.class, () -> auth.register("X1", "a@b.co", null, "long-enough-pw")).status());
        assertEquals(400, assertThrows(ApiException.class, () -> auth.register("Ok Name", "not-an-email", null, "long-enough-pw")).status());
        assertEquals(400, assertThrows(ApiException.class, () -> auth.register("Ok Name", "x@adds-demo.invalid", "123", "long-enough-pw")).status());
        assertEquals(400, assertThrows(ApiException.class, () -> auth.register("Ok Name", "x@adds-demo.invalid", null, "short")).status());
        AuthService.Session s = auth.login(NEW_EMAIL, "long-enough-pw");
        assertEquals(u.id(), s.user().id());
        // The stored value is a BCrypt hash, not the password.
        assertEquals(1, TestDb.count("SELECT count(*) FROM users WHERE email = ? AND password_hash LIKE '$2a$10$%'", NEW_EMAIL));
        auth.logout(s.token());
    }

    @Test
    void aadhaarDemoFlagCanBeSet() throws Exception {
        AuthService.Session s = auth.login("demo2@adds-demo.invalid", DEMO_PASSWORD);
        assertFalse(s.user().aadhaarVerified());
        assertTrue(auth.setAadhaarVerified(s.user(), true).aadhaarVerified());
        assertTrue(auth.requireUser(s.token()).aadhaarVerified());
        auth.logout(s.token());
    }
}
