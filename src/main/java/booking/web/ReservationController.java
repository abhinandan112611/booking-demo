package booking.web;

import booking.railway.AuthService;
import booking.railway.CurrentUser;
import booking.railway.ReservationService;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Hold, simulated payment, history and PNR status (Master Prompt 9.4). No SQL, no business rules. */
@RestController
public class ReservationController {

    private final AuthService auth;
    private final ReservationService reservations;

    public ReservationController(AuthService auth, ReservationService reservations) {
        this.auth = auth;
        this.reservations = reservations;
    }

    @PostMapping("/api/reservations/hold")
    public ResponseEntity<JsonNode> hold(@CookieValue(name = AuthService.COOKIE, required = false) String token,
                                         @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                         @RequestBody ReservationService.HoldRequest body) throws SQLException {
        CurrentUser u = auth.requireUser(token);
        ReservationService.ApiResult r = reservations.hold(u, key, body);
        return ResponseEntity.status(r.status()).body(r.body());
    }

    @PostMapping("/api/reservations/{draftId}/pay")
    public ResponseEntity<JsonNode> pay(@CookieValue(name = AuthService.COOKIE, required = false) String token,
                                        @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                        @PathVariable("draftId") String draftId,
                                        @RequestBody(required = false) ReservationService.PayRequest body) throws SQLException {
        CurrentUser u = auth.requireUser(token);
        ReservationService.ApiResult r = reservations.pay(u, draftId, key, body);
        return ResponseEntity.status(r.status()).body(r.body());
    }

    @GetMapping("/api/reservations")
    public List<Map<String, Object>> history(@CookieValue(name = AuthService.COOKIE, required = false) String token)
            throws SQLException {
        return reservations.history(auth.requireUser(token));
    }

    @GetMapping("/api/pnr/{pnr}")
    public Map<String, Object> pnr(@CookieValue(name = AuthService.COOKIE, required = false) String token,
                                   @PathVariable("pnr") String pnr) throws SQLException {
        return reservations.byPnr(auth.requireUser(token), pnr);
    }
}
