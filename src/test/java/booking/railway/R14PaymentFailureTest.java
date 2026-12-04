package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * R14: payment failure and payment timeout. 5-second holds. After a simulated failure/timeout there is no
 * booking row, the draft is FAILED/EXPIRED, and the berths are free again once the hold has expired (lazy
 * expiry, no cleanup job). A late "success" after expiry is REJECTED_HOLD_EXPIRED.
 */
class R14PaymentFailureTest {

    @Test
    void paymentFailureAndTimeoutLeaveNoBooking() throws Exception {
        TestDb.reset();
        ReservationService svc = Fixture.service(5);
        int run = Fixture.runId("ADX04", Fixture.today().plusDays(16));
        try (Evidence ev = new Evidence("r14-payment-failure")) {
            long free0 = Fixture.free(run, "SL", "GENERAL");
            ev.log("R14 payment failure/timeout: run=" + run + " class=SL GENERAL hold=5 s free=" + free0);
            boolean pass = true;
            String[][] cases = {{"FAILURE", "FAILED"}, {"TIMEOUT", "EXPIRED"}};
            int k = 0;
            for (String[] cs : cases) {
                CurrentUser u = Fixture.loadUser(301 + k++);
                long freeBefore = Fixture.free(run, "SL", "GENERAL");
                ReservationService.ApiResult h = svc.hold(u, Fixture.key(), Fixture.hold("ADX04", run, "SL", "GENERAL", 2, null));
                String draft = h.body().get("draftId").asText();
                long freeHeld = Fixture.free(run, "SL", "GENERAL");
                ReservationService.ApiResult p = svc.pay(u, draft, Fixture.key(), new ReservationService.PayRequest(cs[0], null));
                String state = stateOf(draft);
                long bookingRows = TestDb.count("SELECT count(*) FROM bookings WHERE user_id = ?", u.id());
                ev.log(cs[0] + ": hold=" + h.status() + " free while held=" + freeHeld + " pay=" + p.status()
                        + " draft state=" + state + " booking rows=" + bookingRows);
                pass &= h.status() == 201 && p.status() == 200 && cs[1].equals(state) && bookingRows == 0 && freeHeld == freeBefore - 2;
                assertEquals(201, h.status());
                assertEquals(freeBefore - 2, freeHeld);
                assertEquals(200, p.status());
                assertEquals(cs[1], state);
                assertEquals(0, bookingRows);
            }
            // Late success after expiry
            CurrentUser late = Fixture.loadUser(310);
            ReservationService.ApiResult h = svc.hold(late, Fixture.key(), Fixture.hold("ADX04", run, "SL", "GENERAL", 1, null));
            ev.log("late payer holds 1 berth: " + h.status() + "; waiting 7 s (hold 5 s)");
            Thread.sleep(7000);
            long freeAfter = Fixture.free(run, "SL", "GENERAL");
            ReservationService.ApiResult p = svc.pay(late, h.body().get("draftId").asText(), Fixture.key(),
                    new ReservationService.PayRequest("SUCCESS", null));
            String lateState = stateOf(h.body().get("draftId").asText());
            ev.log("after expiry: free=" + freeAfter + " (before any hold " + free0 + "), late SUCCESS -> " + p.status() + " "
                    + p.body().get("error").asText() + ", draft state=" + lateState);
            long rows = TestDb.count("SELECT count(*) FROM bookings");
            ev.log("booking rows in addsdb_test after R14: " + rows);
            pass &= freeAfter == free0 && p.status() == 409 && "REJECTED_HOLD_EXPIRED".equals(p.body().get("error").asText())
                    && "EXPIRED".equals(lateState) && rows == 0;
            ev.finish(TestDb.doubleBookedSlots(), pass,
                    "failure/timeout: no booking row, draft FAILED/EXPIRED, berths free after expiry; late success rejected");
            assertEquals(free0, freeAfter);
            assertEquals(409, p.status());
            assertEquals("REJECTED_HOLD_EXPIRED", p.body().get("error").asText());
            assertEquals("EXPIRED", lateState);
            assertEquals(0, rows);
        }
    }

    private static String stateOf(String draft) throws Exception {
        try (java.sql.Connection c = TestDb.dataSource().getConnection();
             java.sql.PreparedStatement ps = c.prepareStatement("SELECT state FROM booking_drafts WHERE id = ?::uuid")) {
            ps.setString(1, draft);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }
}
