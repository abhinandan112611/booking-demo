package booking.web;

import booking.railway.AuthService;
import booking.railway.CancellationService;
import org.springframework.web.bind.annotation.RequestParam;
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

/** Hold, simulated payment (legacy outcome or test gateway), draft view, history and PNR status (Master Prompt 9.4). No SQL, no business rules. */
@RestController
public class ReservationController {

    private final AuthService auth;
    private final ReservationService reservations;
    private final CancellationService cancellations;

    public ReservationController(AuthService auth, ReservationService reservations, CancellationService cancellations) {
        this.auth = auth;
        this.reservations = reservations;
        this.cancellations = cancellations;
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

    /** Booking draft as the payment gateway page shows it (owner only). */
    @GetMapping("/api/reservations/drafts/{draftId}")
    public Map<String, Object> draft(@CookieValue(name = AuthService.COOKIE, required = false) String token,
                                     @PathVariable("draftId") String draftId) throws SQLException {
        return reservations.draft(auth.requireUser(token), draftId);
    }

    @GetMapping("/api/reservations")
    public List<Map<String, Object>> history(@CookieValue(name = AuthService.COOKIE, required = false) String token)
            throws SQLException {
        return reservations.history(auth.requireUser(token));
    }

    @GetMapping("/api/reservations/{pnr}/refund-preview")
    public Map<String, Object> refundPreview(@CookieValue(name = AuthService.COOKIE, required = false) String token,
                                             @PathVariable("pnr") String pnr,
                                             @RequestParam(name = "bookingIds", required = false) List<Integer> bookingIds)
            throws SQLException {
        return cancellations.preview(auth.requireUser(token), pnr, bookingIds);
    }

    @PostMapping("/api/reservations/{pnr}/cancel")
    public Map<String, Object> cancel(@CookieValue(name = AuthService.COOKIE, required = false) String token,
                                      @PathVariable("pnr") String pnr,
                                      @RequestBody(required = false) CancellationService.CancelRequest body) throws SQLException {
        return cancellations.cancel(auth.requireUser(token), pnr, body == null ? null : body.bookingIds());
    }

    @GetMapping("/api/pnr/{pnr}")
    public Map<String, Object> pnr(@CookieValue(name = AuthService.COOKIE, required = false) String token,
                                   @PathVariable("pnr") String pnr) throws SQLException {
        return reservations.byPnr(auth.requireUser(token), pnr);
    }
}
