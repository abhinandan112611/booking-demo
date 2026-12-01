package booking.railway;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Demo-grade accounts and sessions (Master Prompt 8.1, Phase 5).
 * <ul>
 *   <li>Passwords: BCrypt (cost 10) only; the password itself is never stored or logged.</li>
 *   <li>Login answers 401 with ONE body for every failure: unknown email, wrong password, empty password,
 *       or a user whose password_hash is NULL (the 10,000 load-test users). An empty password or a NULL hash
 *       is never passed to BCrypt as a candidate match; a fixed dummy hash is checked instead so the
 *       response time does not reveal whether the account exists.</li>
 *   <li>Session: 32 random bytes (URL-safe Base64) sent as an HttpOnly cookie; only its SHA-256 is stored.</li>
 * </ul>
 */
@Service
public class AuthService {

    public static final String COOKIE = "ADDS_SESSION";
    public static final int SESSION_HOURS = 8;

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,180}\\.[A-Za-z]{2,24}$");
    private static final Pattern NAME = Pattern.compile("^[A-Za-z]+( [A-Za-z]+)*$");
    private static final Pattern MOBILE = Pattern.compile("^[0-9]{10}$");
    private static final Pattern TOKEN = Pattern.compile("^[A-Za-z0-9_-]{43}$");

    private final DataSource dataSource;
    private final AuthRepository repo;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(10);
    private final SecureRandom random = new SecureRandom();
    private final String dummyHash;

    public AuthService(DataSource dataSource, AuthRepository repo) {
        this.dataSource = dataSource;
        this.repo = repo;
        byte[] b = new byte[16];
        random.nextBytes(b);
        this.dummyHash = encoder.encode(HexFormat.of().formatHex(b));
    }

    /** Result of a successful login or registration: the raw token goes only into the cookie. */
    public record Session(String token, CurrentUser user) {
    }

    public CurrentUser register(String name, String email, String mobile, String password) throws SQLException {
        String n = name == null ? "" : name.trim();
        String e = email == null ? "" : email.trim().toLowerCase();
        String m = mobile == null || mobile.isBlank() ? null : mobile.trim();
        if (n.isEmpty() || n.length() > 60 || !NAME.matcher(n).matches()) {
            throw ApiException.badRequest("NAME_INVALID", "Name: 1-60 letters and single spaces.");
        }
        if (e.length() > 254 || !EMAIL.matcher(e).matches()) {
            throw ApiException.badRequest("EMAIL_INVALID", "Enter a valid email address.");
        }
        if (m != null && !MOBILE.matcher(m).matches()) {
            throw ApiException.badRequest("MOBILE_INVALID", "Mobile: 10 digits.");
        }
        if (password == null || password.length() < 8 || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw ApiException.badRequest("PASSWORD_INVALID", "Password: 8 to 72 characters.");
        }
        String hash = encoder.encode(password);
        try (Connection c = dataSource.getConnection()) {
            int id = repo.insertUser(c, n, e, m, hash);
            log.info("event=USER_REGISTERED user_id={}", id);
            return new CurrentUser(id, n, e, false);
        } catch (SQLException ex) {
            if ("23505".equals(ex.getSQLState())) {
                throw ApiException.conflict("EMAIL_TAKEN", "An account with this email already exists.");
            }
            throw ex;
        }
    }

    /** Checks the password; on success creates a session. Every failure is the same 401. */
    public Session login(String email, String password) throws SQLException {
        String e = email == null ? "" : email.trim();
        boolean passwordGiven = password != null && !password.isEmpty()
                && password.getBytes(StandardCharsets.UTF_8).length <= 72;
        try (Connection c = dataSource.getConnection()) {
            Optional<AuthRepository.LoginRow> row = e.isEmpty() || e.length() > 254
                    ? Optional.empty() : repo.findLogin(c, e);
            String hash = row.map(AuthRepository.LoginRow::passwordHash).orElse(null);
            boolean ok;
            if (hash == null || !passwordGiven) {
                // Same cost as a real check, but the result is ignored: never a match.
                encoder.matches("not-a-match", dummyHash);
                ok = false;
            } else {
                ok = encoder.matches(password, hash);
            }
            if (!ok) {
                log.info("event=LOGIN_FAILED");
                throw ApiException.unauthorizedLogin();
            }
            int userId = row.get().id();
            String token = newToken();
            repo.insertSession(c, sha256(token), userId, SESSION_HOURS);
            CurrentUser u = repo.findSessionUser(c, sha256(token)).orElseThrow();
            log.info("event=LOGIN_OK user_id={}", userId);
            return new Session(token, u);
        }
    }

    /** The user of the session cookie, or 401. */
    public CurrentUser requireUser(String token) throws SQLException {
        return findUser(token).orElseThrow(ApiException::unauthorized);
    }

    public Optional<CurrentUser> findUser(String token) throws SQLException {
        if (token == null || !TOKEN.matcher(token).matches()) {
            return Optional.empty();
        }
        try (Connection c = dataSource.getConnection()) {
            return repo.findSessionUser(c, sha256(token));
        }
    }

    public void logout(String token) throws SQLException {
        if (token == null || !TOKEN.matcher(token).matches()) {
            return;
        }
        try (Connection c = dataSource.getConnection()) {
            repo.deleteSession(c, sha256(token));
        }
    }

    /** Simulated Aadhaar verification: only sets a flag; no real Aadhaar data is collected. */
    public CurrentUser setAadhaarVerified(CurrentUser user, boolean verified) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            repo.setAadhaarVerified(c, user.id(), verified);
        }
        log.info("event=AADHAAR_DEMO_FLAG user_id={} verified={}", user.id(), verified);
        return new CurrentUser(user.id(), user.name(), user.email(), verified);
    }

    private String newToken() {
        byte[] b = new byte[32];
        random.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
