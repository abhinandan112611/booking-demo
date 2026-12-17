package booking.railway;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Brute-force protection for the HTTP login (and the registration rate limit). Wraps the UNCHANGED
 * AuthService.login/register, so the service-layer tests and load tests are not affected.
 *
 * <p>Checked at the START of a login, before the password is looked at, in this order:
 * IP blocklist (403 IP_BLOCKED) -> IP request rate (429 RATE_LIMITED) -> account lockout (423 ACCOUNT_LOCKED)
 * -> progressive delay (429 TOO_SOON) -> CAPTCHA (400 CAPTCHA_REQUIRED / CAPTCHA_INVALID).
 * A wrong password is 401 (same body for unknown and real emails) and may create an account lock, a 30-minute
 * IP block (too many failures) or a 24-hour IP block (password spraying / high velocity; loopback exempt by default).
 *
 * <p>All state is in PostgreSQL (login_attempts, security_blocks, login_counter_resets, captcha_challenges) and every
 * window is measured with now(), so it is shared by several app instances and survives restarts. The checks and the
 * recording run in short transactions that hold transaction-level advisory locks on the IP and the email, so two
 * parallel requests cannot both slip under a limit. A second attempt for an email while one is still being checked
 * is TOO_SOON. Rejected ("BLOCKED") attempts are recorded but never count as failures, and every counter restarts
 * when a lock/block on its value is created or lifted, so a lock can never extend itself.
 */
@Service
public class LoginProtectionService {

    public static final String IP_BLOCKED = "IP_BLOCKED";
    public static final String RATE_LIMITED = "RATE_LIMITED";
    public static final String ACCOUNT_LOCKED = "ACCOUNT_LOCKED";
    public static final String TOO_SOON = "TOO_SOON";
    public static final String CAPTCHA_REQUIRED = "CAPTCHA_REQUIRED";
    public static final String CAPTCHA_INVALID = "CAPTCHA_INVALID";
    public static final String INVALID_CREDENTIALS = "INVALID_CREDENTIALS";

    private static final Logger log = LoggerFactory.getLogger(LoginProtectionService.class);
    private static final int IN_FLIGHT_SECONDS = 30;

    private final DataSource dataSource;
    private final AuthService auth;
    private final SecurityBlockService blocks;
    private final CaptchaProvider captcha;
    private final LoginProtectionSettings s;

    public LoginProtectionService(DataSource dataSource, AuthService auth, SecurityBlockService blocks,
                                  List<CaptchaProvider> providers, LoginProtectionSettings settings) {
        this.dataSource = dataSource;
        this.auth = auth;
        this.blocks = blocks;
        this.s = settings;
        this.captcha = providers.stream().filter(p -> p.name().equals(settings.captchaProvider())).findFirst()
                .orElseThrow(() -> new IllegalStateException("Unknown CAPTCHA provider: " + settings.captchaProvider()));
    }

    public LoginProtectionSettings settings() {
        return s;
    }

    // ------------------------------------------------------------------ errors

    static ApiException error(int status, String code, String message, Integer retryAfter, boolean captchaRequired) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("code", code);
        d.put("retry_after_seconds", retryAfter);
        d.put("captcha_required", captchaRequired);
        return new ApiException(status, code, message, d);
    }

    /** The wrong-credentials answer: the unchanged 401 LOGIN_FAILED body plus code / retry_after_seconds / captcha_required. */
    static ApiException invalidCredentials(Integer retryAfter, boolean captchaRequired) {
        ApiException base = ApiException.unauthorizedLogin();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("code", INVALID_CREDENTIALS);
        d.put("retry_after_seconds", retryAfter);
        d.put("captcha_required", captchaRequired);
        return new ApiException(base.status(), base.code(), base.getMessage(), d);
    }

    private static ApiException ipBlocked(SecurityBlockService.Block b, boolean captchaRequired) {
        String m = b.expiresAt() == null
                ? "Requests from this network address have been blocked by an administrator."
                : "Requests from this network address are temporarily blocked.";
        return error(403, IP_BLOCKED, m, b.secondsLeft(), captchaRequired);
    }

    private static ApiException accountLocked(SecurityBlockService.Block b) {
        return error(423, ACCOUNT_LOCKED, "Too many failed login attempts. This account is temporarily locked.",
                b.secondsLeft(), false);
    }

    // ------------------------------------------------------------------ login

    /** Login with every protection. ip must be a normalised IP literal (booking.web.ClientIp). */
    public AuthService.Session login(String email, String password, String ip, String userAgent,
                                     String captchaId, String captchaAnswer) throws SQLException {
        String e = SecurityBlockService.normalizeEmail(email);
        long attemptId = beforePassword(e, ip, userAgent, captchaId, captchaAnswer);
        AuthService.Session session;
        try {
            session = auth.login(email, password);
        } catch (ApiException ex) {
            if (ex.status() == 401) {
                throw afterFailure(attemptId, e, ip);
            }
            finish(attemptId, "ERROR", ex.code(), null);
            throw ex;
        } catch (SQLException | RuntimeException ex) {
            finishQuietly(attemptId);
            throw ex;
        }
        finish(attemptId, "SUCCESS", null, session.user().id());
        return session;
    }

    /** The five checks. On rejection the attempt is stored as BLOCKED (reason = code) and the error thrown. */
    long beforePassword(String email, String ip, String ua, String captchaId, String captchaAnswer) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                lock(c, "ip:" + ip);
                lock(c, "email:" + email);
                ApiException reject = checks(c, email, ip, captchaId, captchaAnswer);
                if (reject != null) {
                    insertAttempt(c, "LOGIN", email, ip, ua, "BLOCKED", reject.code());
                    c.commit();
                    log.info("event=LOGIN_REJECTED code={} ip={}", reject.code(), ip);
                    throw reject;
                }
                long id = insertAttempt(c, "LOGIN", email, ip, ua, "PENDING", null);
                c.commit();
                return id;
            } catch (SQLException | RuntimeException ex) {
                rollback(c);
                throw ex;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    private ApiException checks(Connection c, String email, String ip, String captchaId, String captchaAnswer)
            throws SQLException {
        // 1. IP blocklist
        Optional<SecurityBlockService.Block> ipBlock = blocks.active(c, SecurityBlockService.IP, ip);
        if (ipBlock.isPresent()) {
            return ipBlocked(ipBlock.get(), false);
        }
        // 2. Request rate per IP
        Integer wait = rateWait(c, "LOGIN", ip, 60, s.ipMaxRequestsPerMinute());
        if (wait != null) {
            return error(429, RATE_LIMITED, "Too many login requests from this network address. Limit is "
                    + s.ipMaxRequestsPerMinute() + " per minute.", wait, false);
        }
        // 3. Account lockout: the password is not checked at all while locked
        Optional<SecurityBlockService.Block> lock = blocks.active(c, SecurityBlockService.ACCOUNT, email);
        if (lock.isPresent()) {
            return accountLocked(lock.get());
        }
        boolean captchaNeeded = captchaRequired(c, email, ip);
        // 4. Progressive delay for the email+IP pair (and one attempt at a time per email)
        if (inFlight(c, email)) {
            return error(429, TOO_SOON, "Please wait 1 second before trying again.", 1, captchaNeeded);
        }
        wait = pairWait(c, email, ip);
        if (wait != null) {
            return error(429, TOO_SOON, "Please wait " + wait + (wait == 1 ? " second" : " seconds")
                    + " before trying again.", wait, captchaNeeded);
        }
        // 5. CAPTCHA
        if (captchaNeeded) {
            if (captchaId == null || captchaId.isBlank() || captchaAnswer == null || captchaAnswer.isBlank()) {
                return error(400, CAPTCHA_REQUIRED, "Please complete the CAPTCHA to continue.", null, true);
            }
            if (!captcha.verifyAndConsume(c, captchaId.trim(), captchaAnswer, ip)) {
                return error(400, CAPTCHA_INVALID, "The CAPTCHA answer was wrong or has expired. Please try a new one.",
                        null, true);
            }
        }
        return null;
    }

    /** Records the failure, applies thresholds and detectors, and returns the error to send (423, 403 or 401). */
    ApiException afterFailure(long attemptId, String email, String ip) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                lock(c, "ip:" + ip);
                lock(c, "email:" + email);
                update(c, attemptId, "FAILED", null, null);
                int emailFails = emailFailures(c, email);
                int ipFails = ipFailures(c, ip, s.ipFailureWindowMinutes() * 60);
                log.info("event=LOGIN_FAILED_COUNTED ip={} email_failures={}/{} ip_failures={}/{}",
                        ip, emailFails, s.lockoutMaxFailures(), ipFails, s.ipMaxFailures());
                autoBlocklist(c, ip);
                if (ipFails >= s.ipMaxFailures() && blocks.active(c, SecurityBlockService.IP, ip).isEmpty()) {
                    blocks.create(c, SecurityBlockService.IP, ip, s.ipMaxFailures() + " failed logins within "
                            + s.ipFailureWindowMinutes() + " minutes", SecurityBlockService.AUTOMATIC, s.ipBlockDurationMinutes());
                }
                ApiException out;
                if (emailFails >= s.lockoutMaxFailures()) {
                    Optional<SecurityBlockService.Block> lock = blocks.active(c, SecurityBlockService.ACCOUNT, email);
                    out = accountLocked(lock.isPresent() ? lock.get() : blocks.create(c, SecurityBlockService.ACCOUNT, email,
                            s.lockoutMaxFailures() + " failed logins (last from " + ip + ")",
                            SecurityBlockService.AUTOMATIC, s.lockoutDurationMinutes()));
                } else {
                    Optional<SecurityBlockService.Block> ipBlock = blocks.active(c, SecurityBlockService.IP, ip);
                    boolean captchaNeeded = captchaRequired(c, email, ip);
                    out = ipBlock.isPresent() ? ipBlocked(ipBlock.get(), captchaNeeded)
                            : invalidCredentials(pairWait(c, email, ip), captchaNeeded);
                }
                c.commit();
                return out;
            } catch (SQLException | RuntimeException ex) {
                rollback(c);
                throw ex;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    /** 24-hour block on password spraying or high login velocity. Loopback is exempt when configured. */
    private void autoBlocklist(Connection c, String ip) throws SQLException {
        if (s.autoBlockExemptLoopback() && IpAddresses.isLoopback(ip)) {
            return;
        }
        String reason = null;
        int emails = distinctFailedEmails(c, ip, s.sprayingWindowMinutes() * 60);
        if (emails >= s.sprayingEmailThreshold()) {
            reason = "Password spraying: failed logins for " + emails + " different emails within "
                    + s.sprayingWindowMinutes() + " minutes";
        } else {
            int n = velocity(c, ip, s.velocityWindowSeconds());
            if (n >= s.velocityThreshold()) {
                reason = "High login velocity: " + n + " login attempts within " + s.velocityWindowSeconds() + " seconds";
            }
        }
        if (reason != null && blocks.active(c, SecurityBlockService.IP, ip).isEmpty()) {
            blocks.create(c, SecurityBlockService.IP, ip, reason + " (blocked for " + s.autoBlockDurationHours() + " h)",
                    SecurityBlockService.AUTOMATIC, s.autoBlockDurationHours() * 60);
        }
    }

    // ------------------------------------------------------------------ registration

    /** Registration with the IP blocklist and the per-IP hourly limit; validation and 400/409 answers unchanged. */
    public CurrentUser register(String name, String email, String mobile, String password, String ip, String ua)
            throws SQLException {
        String e = SecurityBlockService.normalizeEmail(email);
        long id;
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                lock(c, "ip:" + ip);
                ApiException reject = null;
                Optional<SecurityBlockService.Block> ipBlock = blocks.active(c, SecurityBlockService.IP, ip);
                if (ipBlock.isPresent()) {
                    reject = ipBlocked(ipBlock.get(), false);
                } else {
                    Integer wait = rateWait(c, "REGISTER", ip, 3600, s.registerMaxPerHour());
                    if (wait != null) {
                        reject = error(429, RATE_LIMITED, "Too many registration requests from this network address. Limit is "
                                + s.registerMaxPerHour() + " per hour.", wait, false);
                    }
                }
                if (reject != null) {
                    insertAttempt(c, "REGISTER", e, ip, ua, "BLOCKED", reject.code());
                    c.commit();
                    log.info("event=REGISTER_REJECTED code={} ip={}", reject.code(), ip);
                    throw reject;
                }
                id = insertAttempt(c, "REGISTER", e, ip, ua, "PENDING", null);
                c.commit();
            } catch (SQLException | RuntimeException ex) {
                rollback(c);
                throw ex;
            } finally {
                c.setAutoCommit(true);
            }
        }
        try {
            CurrentUser u = auth.register(name, email, mobile, password);
            finish(id, "SUCCESS", null, u.id());
            return u;
        } catch (ApiException ex) {
            finish(id, "FAILED", ex.code(), null);
            throw ex;
        } catch (SQLException | RuntimeException ex) {
            finishQuietly(id);
            throw ex;
        }
    }

    // ------------------------------------------------------------------ CAPTCHA

    /** A new challenge, at most captchaMaxPerIpPerMinute per IP. */
    public CaptchaProvider.Challenge newCaptcha(String ip) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                lock(c, "captcha:" + ip);
                try (PreparedStatement ps = c.prepareStatement("SELECT count(*), GREATEST(1, ceil(extract(epoch FROM "
                        + "min(created_at) + interval '60 seconds' - now())))::int FROM captcha_challenges "
                        + "WHERE client_ip = ?::inet AND created_at > now() - interval '60 seconds'")) {
                    ps.setString(1, ip);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        if (rs.getInt(1) >= s.captchaMaxPerIpPerMinute()) {
                            throw error(429, RATE_LIMITED, "Too many CAPTCHA requests. Please wait a moment.", rs.getInt(2), true);
                        }
                    }
                }
                CaptchaProvider.Challenge ch = captcha.create(c, ip);
                c.commit();
                return ch;
            } catch (SQLException | RuntimeException ex) {
                rollback(c);
                throw ex;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    // ------------------------------------------------------------------ counters (all by the DB clock)

    /** "Count from" for an email: window start, last success, last lock created/lifted, last counter reset. */
    private static final String EMAIL_SINCE = "GREATEST(now() - make_interval(secs => ?::int), "
            + "(SELECT max(attempted_at) FROM login_attempts WHERE action = 'LOGIN' AND email = ? AND outcome = 'SUCCESS'), "
            + SecurityBlockService.lastResetSql(SecurityBlockService.ACCOUNT) + ")";
    /** "Count from" for an IP: window start, last block created/lifted, last counter reset. */
    private static final String IP_SINCE = "GREATEST(now() - make_interval(secs => ?::int), "
            + SecurityBlockService.lastResetSql(SecurityBlockService.IP) + ")";

    private static void bindEmailSince(PreparedStatement ps, int i, String email, int seconds) throws SQLException {
        ps.setInt(i, seconds);
        ps.setString(i + 1, email);
        ps.setString(i + 2, email);
        ps.setString(i + 3, email);
    }

    private static void bindIpSince(PreparedStatement ps, int i, String ip, int seconds) throws SQLException {
        ps.setInt(i, seconds);
        ps.setString(i + 1, ip);
        ps.setString(i + 2, ip);
    }

    int emailFailures(Connection c, String email) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM login_attempts WHERE action = 'LOGIN' "
                + "AND email = ? AND outcome = 'FAILED' AND attempted_at > " + EMAIL_SINCE)) {
            ps.setString(1, email);
            bindEmailSince(ps, 2, email, s.lockoutWindowMinutes() * 60);
            return intResult(ps);
        }
    }

    int ipFailures(Connection c, String ip, int seconds) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM login_attempts WHERE action = 'LOGIN' "
                + "AND ip = ?::inet AND outcome = 'FAILED' AND attempted_at > " + IP_SINCE)) {
            ps.setString(1, ip);
            bindIpSince(ps, 2, ip, seconds);
            return intResult(ps);
        }
    }

    private int distinctFailedEmails(Connection c, String ip, int seconds) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(DISTINCT email) FROM login_attempts WHERE action = 'LOGIN' "
                + "AND ip = ?::inet AND outcome = 'FAILED' AND attempted_at > " + IP_SINCE)) {
            ps.setString(1, ip);
            bindIpSince(ps, 2, ip, seconds);
            return intResult(ps);
        }
    }

    /** Password attempts (not the ones rejected before the password check) from the IP within the window. */
    private int velocity(Connection c, String ip, int seconds) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM login_attempts WHERE action = 'LOGIN' "
                + "AND ip = ?::inet AND outcome IN ('PENDING', 'SUCCESS', 'FAILED') AND attempted_at > " + IP_SINCE)) {
            ps.setString(1, ip);
            bindIpSince(ps, 2, ip, seconds);
            return intResult(ps);
        }
    }

    boolean captchaRequired(Connection c, String email, String ip) throws SQLException {
        int t = s.captchaAfterFailures();
        return emailFailures(c, email) >= t || ipFailures(c, ip, s.ipFailureWindowMinutes() * 60) >= t;
    }

    /** Seconds until the email+IP pair may try again after consecutive failures, or null if it may try now. */
    Integer pairWait(Connection c, String email, String ip) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*), extract(epoch FROM now() - max(attempted_at)) "
                + "FROM login_attempts WHERE action = 'LOGIN' AND email = ? AND ip = ?::inet AND outcome = 'FAILED' "
                + "AND attempted_at > GREATEST(" + EMAIL_SINCE + ", " + SecurityBlockService.lastResetSql(SecurityBlockService.IP) + ")")) {
            ps.setString(1, email);
            ps.setString(2, ip);
            bindEmailSince(ps, 3, email, s.lockoutWindowMinutes() * 60);
            ps.setString(7, ip);
            ps.setString(8, ip);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                int delay = s.backoffSeconds(rs.getInt(1));
                double elapsed = rs.getDouble(2);
                if (delay == 0 || rs.wasNull() || elapsed >= delay) {
                    return null;
                }
                return Math.max(1, (int) Math.ceil(delay - elapsed));
            }
        }
    }

    private static boolean inFlight(Connection c, String email) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM login_attempts WHERE action = 'LOGIN' AND email = ? "
                + "AND outcome = 'PENDING' AND attempted_at > now() - make_interval(secs => ?::int)")) {
            ps.setString(1, email);
            ps.setInt(2, IN_FLIGHT_SECONDS);
            return intResult(ps) > 0;
        }
    }

    /** Seconds until the IP is under the limit for the action, or null. Rejections by this limiter are not counted. */
    private static Integer rateWait(Connection c, String action, String ip, int seconds, int max) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*), GREATEST(1, ceil(extract(epoch FROM "
                + "min(attempted_at) + make_interval(secs => ?::int) - now())))::int FROM login_attempts "
                + "WHERE action = ? AND ip = ?::inet AND NOT (outcome = 'BLOCKED' AND reason = 'RATE_LIMITED') "
                + "AND attempted_at > " + IP_SINCE)) {
            ps.setInt(1, seconds);
            ps.setString(2, action);
            ps.setString(3, ip);
            bindIpSince(ps, 4, ip, seconds);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1) >= max ? rs.getInt(2) : null;
            }
        }
    }

    // ------------------------------------------------------------------ recording

    private static long insertAttempt(Connection c, String action, String email, String ip, String ua, String outcome,
                                      String reason) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO login_attempts (action, email, ip, user_agent, outcome, reason) "
                + "VALUES (?, ?, ?::inet, ?, ?, ?) RETURNING id")) {
            ps.setString(1, action);
            ps.setString(2, email);
            ps.setString(3, ip);
            ps.setString(4, ua == null ? null : ua.length() > 255 ? ua.substring(0, 255) : ua);
            ps.setString(5, outcome);
            ps.setString(6, reason);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static void update(Connection c, long id, String outcome, String reason, Integer userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE login_attempts SET outcome = ?, reason = ?, user_id = ? WHERE id = ?")) {
            ps.setString(1, outcome);
            ps.setString(2, reason);
            ps.setObject(3, userId);
            ps.setLong(4, id);
            ps.executeUpdate();
        }
    }

    private void finish(long id, String outcome, String reason, Integer userId) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            update(c, id, outcome, reason, userId);
        }
    }

    /** Marks an attempt ERROR after an unexpected failure; never hides the original exception. */
    private void finishQuietly(long id) {
        try {
            finish(id, "ERROR", "EXCEPTION", null);
        } catch (SQLException | RuntimeException ignored) {
            log.warn("event=ATTEMPT_FINISH_FAILED attempt_id={}", id);
        }
    }

    private static void lock(Connection c, String key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 7301))")) {
            ps.setString(1, key);
            ps.execute();
        }
    }

    private static int intResult(PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static void rollback(Connection c) {
        try {
            c.rollback();
        } catch (SQLException ignored) {
            // the original exception is the one that matters
        }
    }
}
