package booking.web;

import booking.railway.AuthService;
import booking.railway.CurrentUser;
import java.sql.SQLException;
import java.time.Duration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Demo auth endpoints (Master Prompt 8.1, 9.4). No SQL and no business rules here. */
@RestController
public class AuthController {

    public record RegisterRequest(String name, String email, String mobile, String password) {
    }

    public record LoginRequest(String email, String password) {
    }

    public record AadhaarRequest(Boolean verified) {
    }

    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    @PostMapping("/api/auth/register")
    public ResponseEntity<CurrentUser> register(@RequestBody RegisterRequest r) throws SQLException {
        if (r == null) {
            throw new IllegalArgumentException("body required");
        }
        CurrentUser u = auth.register(r.name(), r.email(), r.mobile(), r.password());
        return ResponseEntity.status(201).body(u);
    }

    @PostMapping("/api/auth/login")
    public ResponseEntity<CurrentUser> login(@RequestBody LoginRequest r) throws SQLException {
        if (r == null) {
            throw new IllegalArgumentException("body required");
        }
        AuthService.Session s = auth.login(r.email(), r.password());
        ResponseCookie cookie = ResponseCookie.from(AuthService.COOKIE, s.token())
                .httpOnly(true).sameSite("Lax").path("/").maxAge(Duration.ofHours(AuthService.SESSION_HOURS)).build();
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie.toString()).body(s.user());
    }

    @PostMapping("/api/auth/logout")
    public ResponseEntity<Void> logout(@CookieValue(name = AuthService.COOKIE, required = false) String token)
            throws SQLException {
        auth.logout(token);
        ResponseCookie gone = ResponseCookie.from(AuthService.COOKIE, "")
                .httpOnly(true).sameSite("Lax").path("/").maxAge(0).build();
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, gone.toString()).build();
    }

    @GetMapping("/api/me")
    public CurrentUser me(@CookieValue(name = AuthService.COOKIE, required = false) String token) throws SQLException {
        return auth.requireUser(token);
    }

    /** Simulated Aadhaar verification: sets a demo flag, collects no Aadhaar data. Body optional. */
    @PostMapping("/api/me/aadhaar-demo-verify")
    public CurrentUser aadhaar(@CookieValue(name = AuthService.COOKIE, required = false) String token,
                               @RequestBody(required = false) AadhaarRequest r) throws SQLException {
        CurrentUser u = auth.requireUser(token);
        boolean verified = r == null || r.verified() == null || r.verified();
        return auth.setAadhaarVerified(u, verified);
    }
}
