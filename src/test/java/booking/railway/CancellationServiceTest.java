package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Phase 7: refund preview and cancellation on addsdb_test. */
class CancellationServiceTest {

    private static ReservationService res;
    private static CancellationService cancel;
    private static int run;

    @BeforeAll
    static void setUp() throws Exception {
        TestDb.reset();
        res = Fixture.service(300);
        cancel = new CancellationService(TestDb.dataSource(), new RunRepository(), new ReservationRepository(),
                new RulesProvider(TestDb.dataSource()), 3);
        run = Fixture.runId("ADX01", Fixture.today().plusDays(10));
    }

    static String book(CurrentUser u, ReservationService.HoldRequest req, String otp) throws Exception {
        ReservationService.ApiResult h = res.hold(u, Fixture.key(), req);
        assertEquals(201, h.status(), h.body().toString());
        ReservationService.ApiResult p = res.pay(u, h.body().get("draftId").asText(), Fixture.key(),
                new ReservationService.PayRequest("SUCCESS", otp));
        assertEquals(200, p.status(), p.body().toString());
        return p.body().get("pnr").asText();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> m) {
        return (List<Map<String, Object>>) m.get("passengers");
    }

    @Test
    void fullCancelMoreThan72HoursAheadRefundsFareMinusFlatAndKeepsHistory() throws Exception {
        CurrentUser u = Fixture.loadUser(501);
        long free0 = Fixture.free(run, "SL", "GENERAL");
        String pnr = book(u, Fixture.hold(run, "SL", "GENERAL", 2, null), null);
        Map<String, Object> preview = cancel.preview(u, pnr, null);
        Map<String, Object> done = cancel.cancel(u, pnr, null);
        // SL 1000 km: fare 620.00 per passenger; > 72 h: flat 120 -> refund 500.00 each
        assertEquals(new BigDecimal("1000.00"), done.get("refundTotal"));
        assertEquals(preview.get("refundTotal"), done.get("refundTotal"));
        assertEquals("FLAT", items(done).get(0).get("slab"));
        assertEquals("CANCELLED", done.get("reservationStatus"));
        assertEquals(free0, Fixture.free(run, "SL", "GENERAL"));
        assertEquals(2, TestDb.count("SELECT count(*) FROM bookings b JOIN reservations r ON r.id = b.reservation_id "
                + "WHERE r.pnr = ? AND b.status = 'CANCELLED' AND b.refund_amount = 500.00 AND b.cancelled_at IS NOT NULL", pnr));
        assertEquals(1, TestDb.count("SELECT count(*) FROM reservations WHERE pnr = ? AND status = 'CANCELLED' "
                + "AND cancelled_at IS NOT NULL", pnr));
        ApiException again = assertThrows(ApiException.class, () -> cancel.cancel(u, pnr, null));
        assertEquals(409, again.status());
        assertEquals("NOTHING_TO_CANCEL", again.code());
    }

    @Test
    void partialCancelThenTheRest() throws Exception {
        CurrentUser u = Fixture.loadUser(502);
        String pnr = book(u, Fixture.hold(run, "3A", "GENERAL", 3, null), null);
        List<?> ps = (List<?>) res.byPnr(u, pnr).get("passengers");
        int first = (Integer) ((Map<?, ?>) ps.get(0)).get("bookingId");
        Map<String, Object> one = cancel.cancel(u, pnr, List.of(first));
        assertEquals(1, items(one).size());
        assertEquals("PARTIALLY_CANCELLED", one.get("reservationStatus"));
        assertEquals(409, assertThrows(ApiException.class, () -> cancel.cancel(u, pnr, List.of(first))).status());
        Map<String, Object> rest = cancel.cancel(u, pnr, null);
        assertEquals(2, items(rest).size());
        assertEquals("CANCELLED", rest.get("reservationStatus"));
    }

    @Test
    void within72HoursTheTwentyFivePercentSlabApplies() throws Exception {
        CurrentUser u = Fixture.loadUser(503);
        int soon = Fixture.runId("ADX01", Fixture.today().plusDays(2));   // departs 20:00 two days ahead: 44-68 h away
        String pnr = book(u, Fixture.hold(soon, "SL", "GENERAL", 1, null), null);
        Map<String, Object> p = cancel.preview(u, pnr, null);
        assertEquals("PCT_72_24", items(p).get(0).get("slab"));
        // 25% of 620 = 155 > flat 120 -> refund 465.00
        assertEquals(new BigDecimal("465.00"), p.get("refundTotal"));
    }

    @Test
    void confirmedTatkalCancelRefundsNothing() throws Exception {
        int tRun = Fixture.runId("ADX02", Fixture.today().plusDays(12));
        Fixture.openTatkal(tRun, 10);
        CurrentUser u = Fixture.loadUser(504);
        String pnr = book(u, new ReservationService.HoldRequest(tRun, "SL", "TATKAL", "NDLS", "BPL", Fixture.passengers(1, null)),
                ReservationService.DEMO_OTP);
        Map<String, Object> done = cancel.cancel(u, pnr, null);
        assertEquals(new BigDecimal("0.00"), done.get("refundTotal"));
        assertEquals("TATKAL", items(done).get(0).get("slab"));
    }

    @Test
    void cancelledBerthCanBeBookedAgain() throws Exception {
        int r1A = Fixture.runId("ADX03", Fixture.today().plusDays(14));
        CurrentUser a = Fixture.loadUser(505);
        String pnr = book(a, Fixture.hold("ADX03", r1A, "1A", "GENERAL", 1, null), null);
        int slot = (int) TestDb.count("SELECT b.slot_id FROM bookings b JOIN reservations r ON r.id = b.reservation_id WHERE r.pnr = ?", pnr);
        cancel.cancel(a, pnr, null);
        CurrentUser b = Fixture.loadUser(506);
        String pnr2 = book(b, Fixture.hold("ADX03", r1A, "1A", "GENERAL", 1, null), null);
        // Allocation takes the lowest free id first, so the freed berth is reused.
        assertEquals(slot, TestDb.count("SELECT b.slot_id FROM bookings b JOIN reservations r ON r.id = b.reservation_id WHERE r.pnr = ?", pnr2));
        assertEquals(2, TestDb.count("SELECT count(*) FROM bookings WHERE slot_id = ?", slot));
        assertEquals(1, TestDb.count("SELECT count(*) FROM bookings WHERE slot_id = ? AND status = 'CONFIRMED'", slot));
        assertEquals(0, TestDb.doubleBookedSlots());
    }

    @Test
    void otherUsersPnrAndUnknownPassengerAreNotFound() throws Exception {
        CurrentUser owner = Fixture.loadUser(507);
        String pnr = book(owner, Fixture.hold(run, "2A", "GENERAL", 1, null), null);
        assertEquals(404, assertThrows(ApiException.class, () -> cancel.preview(Fixture.loadUser(508), pnr, null)).status());
        assertEquals(404, assertThrows(ApiException.class, () -> cancel.cancel(owner, pnr, List.of(999999))).status());
        assertEquals(400, assertThrows(ApiException.class, () -> cancel.cancel(owner, "12", null)).status());
    }
}
