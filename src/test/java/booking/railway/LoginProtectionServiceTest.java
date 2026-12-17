package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import booking.web.AdminController;
import java.io.ByteArrayInputStream;
import java.awt.image.BufferedImage;
import java.sql.Connection;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The five login protections against addsdb_test (real PostgreSQL, real BCrypt). Time is simulated by moving stored
 * timestamps back, never by sleeping. Only test emails (lp-*@adds-demo.invalid) and documentation IPs (192.0.2.x,
 * 198.51.100.x, 203.0.113.x) plus the spare loopback 127.0.0.2 are used, and only those rows are cleaned up.
 * Most tests switch the other protections off so each one is seen alone; allDefaultsTogether runs the defaults.
 */
class LoginProtectionServiceTest {

    private static final String PW = "lp-correct-pass-1";
    private static final String RUN = UUID.randomUUID().toString().substring(0, 6);
    private static final String REAL = "lp-real-" + RUN + "@adds-demo.invalid";
    private static final String CAPTCHA_TEXT = "K7MPQ";
    private static AuthService auth;
    private static SecurityBlockService blocks;

    @BeforeAll
    static void setUp() throws Exception {
        auth = new AuthService(TestDb.dataSource(), new AuthRepository());
        blocks = new SecurityBlockService(TestDb.dataSource());
        cleanUp();
        auth.register("Login Protection", REAL, null, PW);
    }

    @BeforeEach
    void clean() throws Exception {
        cleanUp();
    }

    @AfterAll
    static void cleanUpAll() throws Exception {
        cleanUp();
        TestDb.exec("DELETE FROM sessions WHERE user_id IN (SELECT id FROM users WHERE email LIKE 'lp-%@adds-demo.invalid')");
        TestDb.exec("DELETE FROM users WHERE email LIKE 'lp-%@adds-demo.invalid'");
    }

    /** Removes only this test's rows (test emails, documentation IPs, 127.0.0.2). Attempt history of others is untouched. */
    static void cleanUp() throws Exception {
        String ips = "(%1$s <<= '192.0.2.0/24' OR %1$s <<= '198.51.100.0/24' OR %1$s <<= '203.0.113.0/24' OR %1$s = '127.0.0.2' OR %1$s <<= '2001:db8::/32')";
        String vals = "(value LIKE '192.0.2.%' OR value LIKE '198.51.100.%' OR value LIKE '203.0.113.%' OR value = '127.0.0.2' "
                + "OR value LIKE '2001:db8:%' OR value LIKE 'lp-%@adds-demo.invalid')";
        TestDb.exec("DELETE FROM login_attempts WHERE " + String.format(ips, "ip") + " OR email LIKE 'lp-%@adds-demo.invalid'");
        TestDb.exec("DELETE FROM security_blocks WHERE " + vals);
        TestDb.exec("DELETE FROM login_counter_resets WHERE " + vals);
        TestDb.exec("DELETE FROM captcha_challenges WHERE " + String.format(ips, "client_ip"));
        TestDb.exec("DELETE FROM sessions WHERE user_id IN (SELECT id FROM users WHERE email LIKE 'lp-%@adds-demo.invalid')");
    }

    // ------------------------------------------------------------------ helpers

    /** Every protection off; a test turns on the one it checks (with its default value). */
    private static LoginProtectionSettings.Builder quiet() {
        LoginProtectionSettings.Builder b = LoginProtectionSettings.builder();
        b.lockoutMaxFailures = 1000;
        b.ipMaxRequestsPerMinute = 1000;
        b.registerMaxPerHour = 1000;
        b.ipMaxFailures = 1000;
        b.backoffStartAfterFailures = 1000;
        b.captchaAfterFailures = 1000;
        b.sprayingEmailThreshold = 1000;
        b.velocityThreshold = 1000;
        return b;
    }

    private static LoginProtectionService service(LoginProtectionSettings s) {
        return new LoginProtectionService(TestDb.dataSource(), auth, blocks,
                List.of(new ImageCaptchaProvider(s, () -> CAPTCHA_TEXT)), s);
    }

    private static String unknown(String tag) {
        return "lp-" + tag + "-" + RUN + "@adds-demo.invalid";
    }

    private static ApiException attempt(LoginProtectionService p, String email, String pw, String ip) {
        return assertThrows(ApiException.class, () -> p.login(email, pw, ip, "JUnit", null, null));
    }

    private static ApiException attempt(LoginProtectionService p, String email, String pw, String ip, String cid, String ans) {
        return assertThrows(ApiException.class, () -> p.login(email, pw, ip, "JUnit", cid, ans));
    }

    private static void assert401(ApiException e) {
        assertEquals(401, e.status(), e.code() + " " + e.getMessage());
        assertEquals("LOGIN_FAILED", e.code());
        assertEquals("Email or password is wrong.", e.getMessage());
        assertEquals("INVALID_CREDENTIALS", e.details().get("code"));
    }

    private static void assertCode(int status, String code, ApiException e) {
        assertEquals(status, e.status(), e.code() + " " + e.getMessage());
        assertEquals(code, e.code());
        assertEquals(code, e.details().get("code"));
    }

    private static Integer retry(ApiException e) {
        return (Integer) e.details().get("retry_after_seconds");
    }

    private static boolean captcha(ApiException e) {
        return Boolean.TRUE.equals(e.details().get("captcha_required"));
    }

    /** Moves this IP's and email's attempts, blocks and resets back in time (instead of sleeping). */
    private static void age(String ip, String email, int seconds) throws Exception {
        TestDb.exec("UPDATE login_attempts SET attempted_at = attempted_at - make_interval(secs => ?::int) "
                + "WHERE ip = ?::inet OR email = ?", seconds, ip, email);
        TestDb.exec("UPDATE security_blocks SET created_at = created_at - make_interval(secs => ?::int), "
                + "expires_at = expires_at - make_interval(secs => ?::int) WHERE value = host(?::inet) OR value = ?",
                seconds, seconds, ip, email);
        TestDb.exec("UPDATE login_counter_resets SET reset_at = reset_at - make_interval(secs => ?::int) "
                + "WHERE value = host(?::inet) OR value = ?", seconds, ip, email);
    }

    private static long count(String sql, Object... p) throws Exception {
        return TestDb.count(sql, p);
    }

    // ------------------------------------------------------------------ 1. account lockout

    @Test
    void lockoutAfterFiveFailuresAndCorrectPasswordRejectedWhileLocked() throws Exception {
        LoginProtectionSettings.Builder b = quiet();
        b.lockoutMaxFailures = 5;
        LoginProtectionService p = service(b.build());
        String ip = "192.0.2.11";
        for (int i = 1; i <= 4; i++) {
            assert401(attempt(p, REAL, "wrong-" + i, ip));
        }
        ApiException fifth = attempt(p, REAL, "wrong-5", ip);
        assertCode(423, "ACCOUNT_LOCKED", fifth);
        assertTrue(retry(fifth) > 1790 && retry(fifth) <= 1800, "retry " + retry(fifth));
        // Locked: the CORRECT password is rejected without being checked, also from another IP.
        assertCode(423, "ACCOUNT_LOCKED", attempt(p, REAL, PW, ip));
        assertCode(423, "ACCOUNT_LOCKED", attempt(p, REAL, PW, "192.0.2.12"));
        assertEquals(5, count("SELECT count(*) FROM login_attempts WHERE email = ? AND outcome = 'FAILED'", REAL));
        assertEquals(2, count("SELECT count(*) FROM login_attempts WHERE email = ? AND outcome = 'BLOCKED' AND reason = 'ACCOUNT_LOCKED'", REAL));
        assertEquals(1, count("SELECT count(*) FROM security_blocks WHERE block_type = 'ACCOUNT' AND value = ? AND source = 'AUTOMATIC'", REAL));
        assertEquals(0, count("SELECT count(*) FROM sessions s JOIN users u ON u.id = s.user_id WHERE u.email = ?", REAL));
    }

    @Test
    void lockEndsAfterExpiryAndBlockedAttemptsDoNotCountAsFailures() throws Exception {
        LoginProtectionSettings.Builder b = quiet();
        b.lockoutMaxFailures = 5;
        // A 2-hour counting window keeps the blocked attempts inside it after the lock ends, so if they counted as
        // failures the next wrong password would lock again at once.
        b.lockoutWindowMinutes = 120;
        LoginProtectionService p = service(b.build());
        String ip = "192.0.2.13";
        for (int i = 1; i <= 5; i++) {
            attempt(p, REAL, "wrong-" + i, ip);
        }
        for (int i = 0; i < 6; i++) {
            assertCode(423, "ACCOUNT_LOCKED", attempt(p, REAL, "wrong-again", ip));
        }
        assertEquals(1, count("SELECT count(*) FROM security_blocks WHERE block_type = 'ACCOUNT' AND value = ?", REAL));
        age(ip, REAL, 31 * 60);  // the 30-minute lock is over
        // The 6 blocked attempts did not count: the first wrong password after the lock is a plain 401, not a new lock.
        for (int i = 1; i <= 4; i++) {
            assert401(attempt(p, REAL, "wrong-after-" + i, ip));
        }
        assertCode(423, "ACCOUNT_LOCKED", attempt(p, REAL, "wrong-after-5", ip));
        age(ip, REAL, 31 * 60);
        AuthService.Session s = p.login(REAL, PW, ip, "JUnit", null, null);
        assertEquals(REAL, s.user().email());
        auth.logout(s.token());
    }

    @Test
    void successResetsTheEmailCount() throws Exception {
        LoginProtectionSettings.Builder b = quiet();
        b.lockoutMaxFailures = 5;
        LoginProtectionService p = service(b.build());
        String ip = "192.0.2.14";
        for (int i = 0; i < 4; i++) {
            assert401(attempt(p, REAL, "wrong", ip));
        }
        auth.logout(p.login(REAL, PW, ip, "JUnit", null, null).token());
        for (int i = 0; i < 4; i++) {
            assert401(attempt(p, REAL, "wrong", ip));
        }
        assertEquals(1, count("SELECT count(*) FROM login_attempts WHERE email = ? AND outcome = 'SUCCESS'", REAL));
    }

    // ------------------------------------------------------------------ 2. IP rate limiting

    @Test
    void ipRateLimitOf20PerMinute() throws Exception {
        LoginProtectionSettings.Builder b = quiet();
        b.ipMaxRequestsPerMinute = 20;
        LoginProtectionService p = service(b.build());
        String ip = "198.51.100.21";
        for (int i = 0; i < 20; i++) {
            auth.logout(p.login(REAL, PW, ip, "JUnit", null, null).token());
        }
        ApiException e = attempt(p, REAL, PW, ip);
        assertCode(429, "RATE_LIMITED", e);
        assertTrue(retry(e) >= 1 && retry(e) <= 60, "retry " + retry(e));
        assertCode(429, "RATE_LIMITED", attempt(p, unknown("rate"), PW, ip));
        // Another IP is not affected.
        auth.logout(p.login(REAL, PW, "198.51.100.22", "JUnit", null, null).token());
        age("198.51.100.21", "-", 61);
        auth.logout(p.login(REAL, PW, ip, "JUnit", null, null).token());
    }

    @Test
    void ipBlockedFor30MinutesAfter10Failures() throws Exception {
        LoginProtectionSettings.Builder b = quiet();
        b.ipMaxFailures = 10;
        LoginProtectionService p = service(b.build());
        String ip = "198.51.100.23";
        for (int i = 1; i <= 9; i++) {
            assert401(attempt(p, unknown("ipf" + i), "wrong", ip));
        }
        ApiException tenth = attempt(p, unknown("ipf10"), "wrong", ip);
        assertCode(403, "IP_BLOCKED", tenth);
        assertTrue(retry(tenth) > 1790 && retry(tenth) <= 1800, "retry " + retry(tenth));
        // Even a correct password is refused from that IP; other IPs can still log in.
        assertCode(403, "IP_BLOCKED", attempt(p, REAL, PW, ip));
        auth.logout(p.login(REAL, PW, "198.51.100.24", "JUnit", null, null).token());
        assertEquals(1, count("SELECT count(*) FROM security_blocks WHERE block_type = 'IP' AND value = ? AND source = 'AUTOMATIC' "
                + "AND reason LIKE '10 failed logins%'", ip));
        age(ip, "-", 31 * 60);
        auth.logout(p.login(REAL, PW, ip, "JUnit", null, null).token());
    }

    @Test
    void registrationRateLimitOf20PerHourAndUnchanged400() throws Exception {
        LoginProtectionSettings.Builder b = quiet();
        b.registerMaxPerHour = 20;
        LoginProtectionService p = service(b.build());
        String ip = "198.51.100.25";
        for (int i = 0; i < 20; i++) {
            ApiException e = assertThrows(ApiException.class,
                    () -> p.register("Bad1", unknown("reg"), null, "long-enough-pw", ip, "JUnit"));
            assertEquals(400, e.status());
            assertEquals("NAME_INVALID", e.code());
            assertEquals("Name: 1-60 letters and single spaces.", e.getMessage());
            assertTrue(e.details().isEmpty(), "400 body unchanged");
        }
        ApiException e = assertThrows(ApiException.class,
                () -> p.register("Good Name", unknown("reg21"), null, "long-enough-pw", ip, "JUnit"));
        assertCode(429, "RATE_LIMITED", e);
        assertTrue(retry(e) > 3500 && retry(e) <= 3600, "retry " + retry(e));
        assertEquals(0, count("SELECT count(*) FROM users WHERE email = ?", unknown("reg21")));
        assertEquals(20, count("SELECT count(*) FROM login_attempts WHERE action = 'REGISTER' AND ip = ?::inet AND outcome = 'FAILED' "
                + "AND reason = 'NAME_INVALID'", ip));
    }

    // ------------------------------------------------------------------ 3. progressive delay

    @Test
    void progressiveDelayRejectsEarlyAttemptsWithoutSleeping() throws Exception {
        LoginProtectionSettings.Builder b = quiet();
        b.backoffStartAfterFailures = 2;
        LoginProtectionService p = service(b.build());
        String ip = "203.0.113.31";
        String email = unknown("delay");
        ApiException f1 = attempt(p, email, "wrong", ip);
        assert401(f1);
        assertNull(retry(f1));
        ApiException f2 = attempt(p, email, "wrong", ip);
        assert401(f2);
        assertEquals(1, retry(f2));
        ApiException early = attempt(p, email, "wrong", ip);
        assertCode(429, "TOO_SOON", early);
        assertEquals(1, retry(early));
        assertEquals("Please wait 1 second before trying again.", early.getMessage());
        // The same email from another IP is a different pair: not delayed.
        assert401(attempt(p, email, "wrong", "203.0.113.32"));
        age(ip, email, 2);
        ApiException f3 = attempt(p, email, "wrong", ip);
        assert401(f3);
        assertEquals(2, retry(f3));
        assertCode(429, "TOO_SOON", attempt(p, email, "wrong", ip));
        age(ip, email, 3);
        assertEquals(4, retry(attempt(p, email, "wrong", ip)));
        assertEquals(2, count("SELECT count(*) FROM login_attempts WHERE email = ? AND outcome = 'BLOCKED' AND reason = 'TOO_SOON'", email));
        // 1, 2, 4, 8 ... capped at 60
        LoginProtectionSettings d = LoginProtectionSettings.defaults();
        assertEquals(List.of(0, 0, 1, 2, 4, 8, 16, 32, 60, 60), List.of(d.backoffSeconds(0), d.backoffSeconds(1), d.backoffSeconds(2),
                d.backoffSeconds(3), d.backoffSeconds(4), d.backoffSeconds(5), d.backoffSeconds(6), d.backoffSeconds(7),
                d.backoffSeconds(8), d.backoffSeconds(100)));
    }

    // ------------------------------------------------------------------ 4. CAPTCHA

    @Test
    void captchaRequiredAfterThreeFailuresAndWrongExpiredReusedRejected() throws Exception {
        LoginProtectionSettings.Builder b = quiet();
        b.captchaAfterFailures = 3;
        LoginProtectionSettings s = b.build();
        LoginProtectionService p = service(s);
        String ip = "203.0.113.41";
        assertFalse(captcha(attempt(p, REAL, "wrong", ip)));
        assertFalse(captcha(attempt(p, REAL, "wrong", ip)));
        ApiException third = attempt(p, REAL, "wrong", ip);
        assert401(third);
        assertTrue(captcha(third));
        ApiException none = attempt(p, REAL, PW, ip);
        assertCode(400, "CAPTCHA_REQUIRED", none);
        assertTrue(captcha(none));

        CaptchaProvider.Challenge c1 = p.newCaptcha(ip);
        assertTrue(c1.image().startsWith("data:image/png;base64,"));
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(c1.image().substring(22))));
        assertEquals(200, img.getWidth());
        assertEquals(300, c1.expiresInSeconds());
        // Only a salted hash is stored, never the answer.
        assertEquals(0, count("SELECT count(*) FROM captcha_challenges WHERE id = ?::uuid AND (answer_hash ILIKE '%' || ? || '%' "
                + "OR salt ILIKE '%' || ? || '%')", c1.captchaId(), CAPTCHA_TEXT, CAPTCHA_TEXT));
        assertCode(400, "CAPTCHA_INVALID", attempt(p, REAL, PW, ip, c1.captchaId(), "WRONG"));
        // Reused (already consumed by the wrong answer) even with the right answer:
        assertCode(400, "CAPTCHA_INVALID", attempt(p, REAL, PW, ip, c1.captchaId(), CAPTCHA_TEXT));
        // Expired:
        CaptchaProvider.Challenge c2 = p.newCaptcha(ip);
        TestDb.exec("UPDATE captcha_challenges SET expires_at = now() - interval '1 second' WHERE id = ?::uuid", c2.captchaId());
        assertCode(400, "CAPTCHA_INVALID", attempt(p, REAL, PW, ip, c2.captchaId(), CAPTCHA_TEXT));
        // Asked for from another IP:
        CaptchaProvider.Challenge c3 = p.newCaptcha("203.0.113.42");
        assertCode(400, "CAPTCHA_INVALID", attempt(p, REAL, PW, ip, c3.captchaId(), CAPTCHA_TEXT));
        // Not a UUID:
        assertCode(400, "CAPTCHA_INVALID", attempt(p, REAL, PW, ip, "'; select 1; --", CAPTCHA_TEXT));
        // Right answer, any case, with spaces: then the password is checked and the login succeeds.
        CaptchaProvider.Challenge c4 = p.newCaptcha(ip);
        AuthService.Session ok = p.login(REAL, PW, ip, "JUnit", c4.captchaId(), " k7mpq ");
        auth.logout(ok.token());
        // Single use after success too.
        assertCode(400, "CAPTCHA_INVALID", attempt(p, REAL, "wrong", ip, c4.captchaId(), CAPTCHA_TEXT));
        // CAPTCHA rejections are BLOCKED rows, not failures.
        assertEquals(3, count("SELECT count(*) FROM login_attempts WHERE email = ? AND outcome = 'FAILED'", REAL));
    }

    @Test
    void captchaAlsoRequiredAfterThreeFailuresFromOneIp() throws Exception {
        LoginProtectionSettings.Builder b = quiet();
        b.captchaAfterFailures = 3;
        LoginProtectionService p = service(b.build());
        String ip = "203.0.113.43";
        attempt(p, unknown("c1"), "wrong", ip);
        attempt(p, unknown("c2"), "wrong", ip);
        assertTrue(captcha(attempt(p, unknown("c3"), "wrong", ip)));
        assertCode(400, "CAPTCHA_REQUIRED", attempt(p, REAL, PW, ip));
    }

    @Test
    void captchaChallengesAreRateLimitedPerIp() throws Exception {
        LoginProtectionService p = service(quiet().build());
        String ip = "203.0.113.44";
        for (int i = 0; i < 10; i++) {
            assertNotNull(p.newCaptcha(ip).captchaId());
        }
        assertCode(429, "RATE_LIMITED", assertThrows(ApiException.class, () -> p.newCaptcha(ip)));
    }

    // ------------------------------------------------------------------ 5. IP blocklist

    @Test
    void passwordSprayingBlocksIpFor24HoursButNotLoopback() throws Exception {
        LoginProtectionSettings.Builder b = quiet();
        b.sprayingEmailThreshold = 3;
        LoginProtectionService p = service(b.build());
        String ip = "192.0.2.51";
        assert401(attempt(p, unknown("s1"), "wrong", ip));
        assert401(attempt(p, unknown("s2"), "wrong", ip));
        ApiException third = attempt(p, unknown("s3"), "wrong", ip);
        assertCode(403, "IP_BLOCKED", third);
        assertTrue(retry(third) > 24 * 3600 - 10 && retry(third) <= 24 * 3600, "retry " + retry(third));
        assertEquals(1, count("SELECT count(*) FROM security_blocks WHERE value = ? AND source = 'AUTOMATIC' AND reason LIKE 'Password spraying%'", ip));
        assertCode(403, "IP_BLOCKED", attempt(p, REAL, PW, ip));
        assertCode(403, "IP_BLOCKED", assertThrows(ApiException.class,
                () -> p.register("Good Name", unknown("spr"), null, "long-enough-pw", ip, "JUnit")));

        String lo = "127.0.0.2";
        for (int i = 1; i <= 5; i++) {
            assert401(attempt(p, unknown("lo" + i), "wrong", lo));
        }
        assertEquals(0, count("SELECT count(*) FROM security_blocks WHERE value = ?", lo));
    }

    @Test
    void highVelocityBlocksIpFor24HoursButNotLoopback() throws Exception {
        LoginProtectionSettings.Builder b = quiet();
        b.velocityThreshold = 9;
        LoginProtectionService p = service(b.build());
        String ip = "192.0.2.52";
        String email = unknown("vel");
        for (int i = 1; i <= 8; i++) {
            assert401(attempt(p, email, "wrong", ip));
        }
        assertCode(403, "IP_BLOCKED", attempt(p, email, "wrong", ip));
        assertEquals(1, count("SELECT count(*) FROM security_blocks WHERE value = ? AND reason LIKE 'High login velocity%' "
                + "AND expires_at > now() + interval '23 hours 59 minutes'", ip));
        String lo = "127.0.0.2";
        for (int i = 1; i <= 10; i++) {
            assert401(attempt(p, email, "wrong", lo));
        }
        assertEquals(0, count("SELECT count(*) FROM security_blocks WHERE value = ?", lo));
        // Exemption off: loopback is blocked like any other address.
        b.autoBlockExemptLoopback = false;
        assertCode(403, "IP_BLOCKED", attempt(service(b.build()), email, "wrong", lo));
    }

    @Test
    void manuallyBlockedIpIsRejectedOnLoginAndRegistrationUntilUnblocked() throws Exception {
        LoginProtectionService p = service(quiet().build());
        String ip = "203.0.113.50";
        SecurityBlockService.Block blk = blocks.blockIpManually(ip, "JUnit manual block", null);
        assertEquals("MANUAL", blk.source());
        assertNull(blk.secondsLeft());
        ApiException e = attempt(p, REAL, PW, ip);
        assertCode(403, "IP_BLOCKED", e);
        assertNull(retry(e));
        assertEquals("Requests from this network address have been blocked by an administrator.", e.getMessage());
        assertCode(403, "IP_BLOCKED", assertThrows(ApiException.class,
                () -> p.register("Good Name", unknown("man"), null, "long-enough-pw", ip, "JUnit")));
        assertEquals(1, blocks.unblock(SecurityBlockService.IP, ip, "junit"));
        auth.logout(p.login(REAL, PW, ip, "JUnit", null, null).token());
        // With an expiry; and bad input is 400 without any DNS lookup.
        assertTrue(blocks.blockIpManually("203.0.113.51", "for ten minutes", 10).secondsLeft() > 590);
        assertEquals("IP_INVALID", assertThrows(ApiException.class, () -> blocks.blockIpManually("evil.example", "x", null)).code());
        assertEquals("IP_INVALID", assertThrows(ApiException.class, () -> blocks.blockIpManually("203.0.113.0/24", "x", null)).code());
        assertEquals("REASON_INVALID", assertThrows(ApiException.class, () -> blocks.blockIpManually("203.0.113.52", " ", null)).code());
        // IPv6 forms are the same address.
        blocks.blockIpManually("2001:db8::1", "v6", 5);
        try (Connection c = TestDb.dataSource().getConnection()) {
            assertTrue(blocks.active(c, SecurityBlockService.IP, "2001:db8:0:0:0:0:0:1").isPresent());
        }
        blocks.unblock(SecurityBlockService.IP, "2001:db8::1", "junit");
    }

    // ------------------------------------------------------------------ together / privacy / admin

    @Test
    void unknownEmailsBehaveExactlyLikeRealOnes() throws Exception {
        LoginProtectionSettings.Builder b = LoginProtectionSettings.builder();
        b.sprayingEmailThreshold = 1000;   // two emails from one IP would otherwise be "spraying" for a non-loopback IP
        b.ipMaxFailures = 1000;
        b.captchaAfterFailures = 1000;
        LoginProtectionService p = service(b.build());
        String ghost = unknown("ghost");
        String ipReal = "192.0.2.61";
        String ipGhost = "192.0.2.62";
        for (int i = 1; i <= 6; i++) {
            ApiException r = attempt(p, REAL, "wrong", ipReal);
            ApiException g = attempt(p, ghost, "wrong", ipGhost);
            assertEquals(r.status(), g.status(), "step " + i);
            assertEquals(r.code(), g.code(), "step " + i);
            assertEquals(r.getMessage(), g.getMessage(), "step " + i);
            assertEquals(r.details().keySet(), g.details().keySet());
            assertEquals(r.details().get("captcha_required"), g.details().get("captcha_required"));
            Integer rr = retry(r);
            Integer rg = retry(g);
            assertTrue(rr == null ? rg == null : Math.abs(rr - rg) <= 1, "step " + i + ": " + rr + " vs " + rg);
            age(ipReal, REAL, 120);
            age(ipGhost, ghost, 120);
        }
        assertEquals(1, count("SELECT count(*) FROM security_blocks WHERE block_type = 'ACCOUNT' AND value = ?", ghost));
    }

    @Test
    void allDefaultsTogetherOnOneEmail() throws Exception {
        LoginProtectionService p = service(LoginProtectionSettings.defaults());
        String ip = "192.0.2.71";
        ApiException f1 = attempt(p, REAL, "wrong", ip);
        assert401(f1);
        assertFalse(captcha(f1));
        ApiException f2 = attempt(p, REAL, "wrong", ip);
        assertEquals(1, retry(f2));
        assertCode(429, "TOO_SOON", attempt(p, REAL, "wrong", ip));
        age(ip, REAL, 5);
        ApiException f3 = attempt(p, REAL, "wrong", ip);
        assertTrue(captcha(f3));
        assertEquals(2, retry(f3));
        age(ip, REAL, 5);
        // Delay is checked before the CAPTCHA, and its answer says a CAPTCHA will be needed.
        assertCode(400, "CAPTCHA_REQUIRED", attempt(p, REAL, "wrong", ip));
        ApiException f4 = attempt(p, REAL, "wrong", ip, p.newCaptcha(ip).captchaId(), CAPTCHA_TEXT);
        assert401(f4);
        assertEquals(4, retry(f4));
        ApiException soon = attempt(p, REAL, PW, ip);
        assertCode(429, "TOO_SOON", soon);
        assertTrue(captcha(soon));
        age(ip, REAL, 5);
        assertCode(423, "ACCOUNT_LOCKED", attempt(p, REAL, "wrong", ip, p.newCaptcha(ip).captchaId(), CAPTCHA_TEXT));
        assertCode(423, "ACCOUNT_LOCKED", attempt(p, REAL, PW, ip));
        assertEquals(5, count("SELECT count(*) FROM login_attempts WHERE email = ? AND outcome = 'FAILED'", REAL));
        assertEquals(count("SELECT count(*) FROM login_attempts WHERE email = ?", REAL),
                count("SELECT count(*) FROM login_attempts WHERE email = ? AND user_agent = 'JUnit' AND ip = ?::inet", REAL, ip));
    }

    @Test
    void unblockIsAdminOnlyResetsCountersAndKeepsHistory() throws Exception {
        LoginProtectionSettings.Builder b = quiet();
        b.lockoutMaxFailures = 5;
        b.captchaAfterFailures = 3;
        LoginProtectionSettings s = b.build();
        LoginProtectionService p = service(s);
        String ip = "198.51.100.81";
        for (int i = 0; i < 5; i++) {
            attempt(p, REAL, "wrong", ip, p.newCaptcha(ip).captchaId(), CAPTCHA_TEXT);
        }
        assertCode(423, "ACCOUNT_LOCKED", attempt(p, REAL, PW, ip));
        long history = count("SELECT count(*) FROM login_attempts WHERE email = ?", REAL);
        long id;
        try (Connection c = TestDb.dataSource().getConnection()) {
            id = blocks.active(c, SecurityBlockService.ACCOUNT, REAL).orElseThrow().id();
        }
        AdminController admin = new AdminController(new AdminService(TestDb.dataSource(), "lp-admin-token"), blocks, s);
        assertEquals(403, assertThrows(ApiException.class, () -> admin.unblock(null, id)).status());
        assertEquals(403, assertThrows(ApiException.class, () -> admin.unblock("wrong-token", id)).status());
        assertEquals(403, assertThrows(ApiException.class, () -> admin.blocks("wrong-token")).status());
        assertEquals(403, assertThrows(ApiException.class,
                () -> admin.block("wrong-token", new AdminController.BlockRequest("203.0.113.90", "x", null))).status());
        AdminController disabled = new AdminController(new AdminService(TestDb.dataSource(), ""), blocks, s);
        assertEquals("ADMIN_DISABLED", assertThrows(ApiException.class, () -> disabled.unblock("", id)).code());
        assertCode(423, "ACCOUNT_LOCKED", attempt(p, REAL, PW, ip));

        assertTrue(((List<?>) admin.blocks("lp-admin-token").get("blocks")).stream()
                .anyMatch(x -> ((SecurityBlockService.Block) x).id() == id));
        assertEquals(id, admin.unblock("lp-admin-token", id).id());
        assertEquals(404, assertThrows(ApiException.class, () -> admin.unblock("lp-admin-token", id)).status());
        assertEquals(1, count("SELECT count(*) FROM security_blocks WHERE id = ? AND unblocked_by = 'admin' AND unblocked_at IS NOT NULL", id));
        // Counters restarted: no CAPTCHA needed for this email any more (only the IP's failures could ask for one).
        blocks.unblock(SecurityBlockService.IP, ip, "junit");
        auth.logout(p.login(REAL, PW, ip, "JUnit", null, null).token());
        // History kept: every earlier attempt is still there (plus the new ones).
        assertEquals(history + 2, count("SELECT count(*) FROM login_attempts WHERE email = ?", REAL));
    }
}
