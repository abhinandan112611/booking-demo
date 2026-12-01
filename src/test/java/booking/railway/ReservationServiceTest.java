package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Phase 6 functional rules of hold and pay on addsdb_test (one thread). */
class ReservationServiceTest {

    private static ReservationService svc;
    private static int run;        // ADX01, 10 days ahead: General open, Tatkal not yet open
    private static int pastRun;    // ADX01, 3 days ago: closed

    @BeforeAll
    static void setUp() throws Exception {
        TestDb.reset();
        svc = Fixture.service(300);
        LocalDate today = Fixture.today();
        run = Fixture.runId("ADX01", today.plusDays(10));
        pastRun = Fixture.runId("ADX01", LocalDate.of(2026, 11, 28));
    }

    private static ReservationService.ApiResult pay(CurrentUser u, JsonNode held, String outcome, String otp) throws Exception {
        return svc.pay(u, held.get("draftId").asText(), Fixture.key(), new ReservationService.PayRequest(outcome, otp));
    }

    @Test
    void holdThenPayConfirmsEveryPassenger() throws Exception {
        CurrentUser u = Fixture.loadUser(101);
        long before = Fixture.free(run, "3A", "GENERAL");
        ReservationService.ApiResult h = svc.hold(u, Fixture.key(), Fixture.hold(run, "3A", "GENERAL", 2, "LB"));
        assertEquals(201, h.status(), h.body().toString());
        assertEquals(2, h.body().get("berths").size());
        assertEquals("LB", h.body().get("berths").get(0).get("berthType").asText());
        assertEquals(before - 2, Fixture.free(run, "3A", "GENERAL"));

        ReservationService.ApiResult p = pay(u, h.body(), "SUCCESS", null);
        assertEquals(200, p.status(), p.body().toString());
        String pnr = p.body().get("pnr").asText();
        assertTrue(pnr.matches("^[0-9]{10}$"), pnr);
        assertEquals(2, TestDb.count("SELECT count(*) FROM bookings b JOIN reservations r ON r.id = b.reservation_id "
                + "WHERE r.pnr = ? AND b.status = 'CONFIRMED'", pnr));
        assertEquals(2, TestDb.count("SELECT count(*) FROM slots s JOIN bookings b ON b.slot_id = s.id "
                + "JOIN reservations r ON r.id = b.reservation_id WHERE r.pnr = ? AND s.status = 'BOOKED' AND s.held_by IS NULL", pnr));
        Map<String, Object> view = svc.byPnr(u, pnr);
        assertEquals("CONFIRMED", view.get("status"));
        assertEquals(2, ((List<?>) view.get("passengers")).size());
        assertEquals(1, svc.history(u).size());
        assertEquals(0, TestDb.doubleBookedSlots());
    }

    @Test
    void berthPreferenceIsTriedFirst() throws Exception {
        CurrentUser u = Fixture.loadUser(102);
        ReservationService.ApiResult h = svc.hold(u, Fixture.key(), Fixture.hold(run, "SL", "GENERAL", 1, "SU"));
        assertEquals(201, h.status());
        assertEquals("SU", h.body().get("berths").get(0).get("berthType").asText());
    }

    @Test
    void tatkalNeedsTheAadhaarFlag() throws Exception {
        CurrentUser demo3 = Fixture.user(3);
        ApiException e = assertThrows(ApiException.class,
                () -> svc.hold(demo3, Fixture.key(), Fixture.hold(run, "SL", "TATKAL", 1, null)));
        assertEquals(403, e.status());
        assertEquals("TATKAL_REQUIRES_AADHAAR", e.code());
    }

    @Test
    void tatkalTenDaysAheadIsNotYetOpen() throws Exception {
        ApiException e = assertThrows(ApiException.class,
                () -> svc.hold(Fixture.loadUser(103), Fixture.key(), Fixture.hold(run, "SL", "TATKAL", 1, null)));
        assertEquals(403, e.status());
        assertEquals("WINDOW_CLOSED", e.code());
        assertEquals("NOT_YET_OPEN", e.details().get("window"));
    }

    @Test
    void closedRunIsRefused() throws Exception {
        ApiException e = assertThrows(ApiException.class,
                () -> svc.hold(Fixture.loadUser(104), Fixture.key(),
                        new ReservationService.HoldRequest(pastRun, "SL", "GENERAL", "NDLS", "PNBE", Fixture.passengers(1, null))));
        assertEquals(403, e.status());
        assertEquals("CLOSED", e.details().get("window"));
    }

    @Test
    void tatkalWithDemoOverrideNeedsTheDemoOtp() throws Exception {
        int tRun = Fixture.runId("ADX02", Fixture.today().plusDays(12));
        Fixture.openTatkal(tRun, 10);
        CurrentUser u = Fixture.loadUser(105);
        ReservationService.HoldRequest req = new ReservationService.HoldRequest(tRun, "3A", "TATKAL", "NDLS", "BPL",
                Fixture.passengers(2, null));
        ReservationService.ApiResult h = svc.hold(u, Fixture.key(), req);
        assertEquals(201, h.status(), h.body().toString());
        assertTrue(h.body().get("otpRequired").asBoolean());
        assertEquals(403, assertThrows(ApiException.class, () -> pay(u, h.body(), "SUCCESS", "000000")).status());
        ReservationService.ApiResult p = pay(u, h.body(), "SUCCESS", ReservationService.DEMO_OTP);
        assertEquals(200, p.status(), p.body().toString());
        // 3A Tatkal, 705 km: base round(705 x 1.60) + 40 = 1168; Tatkal 30% = 350 (300..400); GST 5% of 1518 = 75.90
        assertEquals(1, TestDb.count("SELECT count(*) FROM reservations WHERE pnr = ? AND quota = 'TATKAL' "
                + "AND tatkal_charge = 700.00 AND base_fare = 2336.00 AND total_fare = 3187.80", p.body().get("pnr").asText()));
    }

    @Test
    void badRequestsAreRefusedBeforeAnyLock() throws Exception {
        CurrentUser u = Fixture.loadUser(106);
        assertEquals(400, assertThrows(ApiException.class,
                () -> svc.hold(u, Fixture.key(), new ReservationService.HoldRequest(run, "SL", "GENERAL", "NDLS", "PNBE",
                        List.of(new BookingValidator.Passenger("A B", 30, "F", null), new BookingValidator.Passenger("A B", 30, "F", null)))))
                .status());
        assertEquals(400, assertThrows(ApiException.class,
                () -> svc.hold(u, null, Fixture.hold(run, "SL", "GENERAL", 1, null))).status());
        assertEquals(400, assertThrows(ApiException.class,
                () -> svc.hold(u, Fixture.key(), Fixture.hold(run, "1A", "TATKAL", 1, null))).status());
        assertEquals(404, assertThrows(ApiException.class,
                () -> svc.hold(u, Fixture.key(), Fixture.hold(999999, "SL", "GENERAL", 1, null))).status());
        assertEquals(404, assertThrows(ApiException.class,
                () -> svc.hold(u, Fixture.key(), Fixture.hold(run, "CC", "GENERAL", 1, null))).status());
    }

    @Test
    void anotherUsersDraftIsNotFoundAndSecondPayIsRejected() throws Exception {
        CurrentUser owner = Fixture.loadUser(107);
        ReservationService.ApiResult h = svc.hold(owner, Fixture.key(), Fixture.hold(run, "2A", "GENERAL", 1, null));
        String draft = h.body().get("draftId").asText();
        assertEquals(404, assertThrows(ApiException.class, () -> svc.pay(Fixture.loadUser(108), draft, Fixture.key(),
                new ReservationService.PayRequest("SUCCESS", null))).status());
        String key = Fixture.key();
        ReservationService.ApiResult first = svc.pay(owner, draft, key, new ReservationService.PayRequest("SUCCESS", null));
        assertEquals(200, first.status());
        ReservationService.ApiResult replay = svc.pay(owner, draft, key, new ReservationService.PayRequest("SUCCESS", null));
        assertEquals(first, replay);
        ReservationService.ApiResult other = svc.pay(owner, draft, Fixture.key(), new ReservationService.PayRequest("SUCCESS", null));
        assertEquals(409, other.status());
        assertEquals("ALREADY_PROCESSED", other.body().get("error").asText());
        assertEquals(1, TestDb.count("SELECT count(*) FROM reservations WHERE user_id = ?", owner.id()));
    }
}
