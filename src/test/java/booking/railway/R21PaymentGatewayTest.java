package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * R21: the ADDS Pay test gateway on addsdb_test. A decline keeps the hold so the user can retry with another
 * method; the third failed attempt, a bank timeout or three wrong OTPs close the draft with no booking; every
 * attempt that reached the simulated bank is one payments row, and a successful one is tied to the PNR.
 */
class R21PaymentGatewayTest {

    private static ReservationService svc;
    private static int run;
    private static int nextUser = 501;

    @BeforeAll
    static void setUp() throws Exception {
        TestDb.reset();
        svc = Fixture.service(300);
        run = Fixture.runId("ADX05", Fixture.today().plusDays(20));
    }

    private static synchronized CurrentUser freshUser() throws Exception {
        return Fixture.loadUser(nextUser++);
    }

    private static String hold(ReservationService s, CurrentUser u, int n) throws Exception {
        ReservationService.ApiResult h = s.hold(u, Fixture.key(), Fixture.hold("ADX05", run, "SL", "GENERAL", n, null));
        assertEquals(201, h.status(), h.body().toString());
        return h.body().get("draftId").asText();
    }

    private static ReservationService.PayRequest upi(String id) {
        return new ReservationService.PayRequest(null, null, "UPI", id, null, null, null);
    }

    private static ReservationService.PayRequest card(String number, String otp) {
        return new ReservationService.PayRequest(null, otp, "CARD", null, number, null, null);
    }

    private static String state(String draft) throws Exception {
        try (var c = TestDb.dataSource().getConnection();
             var ps = c.prepareStatement("SELECT state FROM booking_drafts WHERE id = ?::uuid")) {
            ps.setString(1, draft);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    private static long payments(String draft, String status) throws Exception {
        return TestDb.count("SELECT count(*) FROM payments WHERE draft_id = ?::uuid AND status = ?", draft, status);
    }

    @Test
    void declineThenRetryWithAnotherMethodBooks() throws Exception {
        CurrentUser u = freshUser();
        String draft = hold(svc, u, 2);
        long heldBefore = TestDb.count("SELECT count(*) FROM slots WHERE held_by = ? AND held_until > now()", u.id());

        ReservationService.ApiResult no = svc.pay(u, draft, Fixture.key(), upi("nofunds@addspay"));
        assertEquals(402, no.status(), no.body().toString());
        assertEquals("INSUFFICIENT_FUNDS", no.body().get("error").asText());
        assertTrue(no.body().get("retryable").asBoolean());
        assertEquals(2, no.body().get("attemptsLeft").asInt());
        assertEquals("PENDING", state(draft));
        assertEquals("FAILED", no.body().get("payment").get("status").asText());
        assertEquals(heldBefore, TestDb.count("SELECT count(*) FROM slots WHERE held_by = ? AND held_until > now()", u.id()),
                "a decline keeps the berths held");

        ReservationService.ApiResult ok = svc.pay(u, draft, Fixture.key(), card("4111 1111 1111 1111", ReservationService.DEMO_OTP));
        assertEquals(200, ok.status(), ok.body().toString());
        String pnr = ok.body().get("pnr").asText();
        JsonNode pay = ok.body().get("payment");
        assertEquals("SUCCESS", pay.get("status").asText());
        assertEquals("CARD", pay.get("method").asText());
        assertEquals("Card **** 1111", pay.get("instrument").asText());
        assertTrue(pay.get("txnId").asText().matches("^ADP[0-9]{6}[0-9]{8}$"), pay.toString());
        assertEquals(0, ok.body().get("totalFare").decimalValue().compareTo(pay.get("amount").decimalValue()));

        assertEquals(1, payments(draft, "FAILED"));
        assertEquals(1, payments(draft, "SUCCESS"));
        assertEquals(1, TestDb.count("SELECT count(*) FROM payments p JOIN reservations r ON r.id = p.reservation_id "
                + "WHERE r.pnr = ? AND p.status = 'SUCCESS'", pnr));
        Map<String, Object> ticket = svc.byPnr(u, pnr);
        assertEquals(pay.get("txnId").asText(), ((Map<?, ?>) ticket.get("payment")).get("txnId"));
        Map<String, Object> d = svc.draft(u, draft);
        assertEquals("PAID", d.get("state"));
        assertEquals(pnr, d.get("pnr"));
        assertEquals(2, ((List<?>) d.get("payments")).size());
        assertEquals(0, TestDb.doubleBookedSlots());
    }

    @Test
    void thirdFailedAttemptClosesTheDraft() throws Exception {
        CurrentUser u = freshUser();
        String draft = hold(svc, u, 1);
        ReservationService.ApiResult r1 = svc.pay(u, draft, Fixture.key(), upi("declined@addspay"));
        ReservationService.ApiResult r2 = svc.pay(u, draft, Fixture.key(),
                new ReservationService.PayRequest(null, null, "NETBANKING", null, null, "NWB", "DECLINE"));
        ReservationService.ApiResult r3 = svc.pay(u, draft, Fixture.key(), card("4000000000009995", ReservationService.DEMO_OTP));
        assertEquals(List.of(2, 1, 0), List.of(r1.body().get("attemptsLeft").asInt(), r2.body().get("attemptsLeft").asInt(),
                r3.body().get("attemptsLeft").asInt()));
        assertFalse(r3.body().get("retryable").asBoolean());
        assertEquals("FAILED", r3.body().get("state").asText());
        assertEquals("FAILED", state(draft));
        ReservationService.ApiResult late = svc.pay(u, draft, Fixture.key(), upi("success@addspay"));
        assertEquals(409, late.status());
        assertEquals("ALREADY_PROCESSED", late.body().get("error").asText());
        assertEquals("REVERSED", late.body().get("payment").get("status").asText(), "bank said yes, booking refused");
        assertEquals(3, payments(draft, "FAILED"));
        assertEquals(0, TestDb.count("SELECT count(*) FROM bookings WHERE user_id = ?", u.id()));
    }

    @Test
    void threeWrongOtpsBlockThePayment() throws Exception {
        CurrentUser u = freshUser();
        String draft = hold(svc, u, 1);
        ApiException empty = assertThrows(ApiException.class, () -> svc.pay(u, draft, Fixture.key(), card("4111111111111111", "")));
        assertEquals("OTP_INVALID", empty.code());
        ApiException w1 = assertThrows(ApiException.class, () -> svc.pay(u, draft, Fixture.key(), card("4111111111111111", "000000")));
        assertEquals(2, w1.details().get("otpAttemptsLeft"), "an empty OTP is not counted");
        ApiException w2 = assertThrows(ApiException.class, () -> svc.pay(u, draft, Fixture.key(), card("4111111111111111", "111111")));
        assertEquals(1, w2.details().get("otpAttemptsLeft"));
        ReservationService.ApiResult w3 = svc.pay(u, draft, Fixture.key(), card("4111111111111111", "222222"));
        assertEquals(402, w3.status());
        assertEquals("OTP_ATTEMPTS_EXCEEDED", w3.body().get("error").asText());
        assertEquals("FAILED", state(draft));
        assertEquals(0, TestDb.count("SELECT count(*) FROM bookings WHERE user_id = ?", u.id()));
    }

    @Test
    void bankTimeoutExpiresTheDraft() throws Exception {
        CurrentUser u = freshUser();
        String draft = hold(svc, u, 1);
        ReservationService.ApiResult t = svc.pay(u, draft, Fixture.key(), upi("timeout@addspay"));
        assertEquals(402, t.status());
        assertEquals("BANK_TIMEOUT", t.body().get("error").asText());
        assertFalse(t.body().get("retryable").asBoolean());
        assertEquals("EXPIRED", state(draft));
        assertEquals(1, payments(draft, "TIMEOUT"));
    }

    @Test
    void netBankingApproveAndSlowBank() throws Exception {
        CurrentUser u = freshUser();
        String draft = hold(svc, u, 1);
        ReservationService.ApiResult ok = svc.pay(u, draft, Fixture.key(),
                new ReservationService.PayRequest(null, null, "NETBANKING", null, null, "RVB", "APPROVE"));
        assertEquals(200, ok.status(), ok.body().toString());
        assertEquals("Riverside Sample Bank", ok.body().get("payment").get("instrument").asText());

        ReservationService slow = new ReservationService(TestDb.dataSource(), new RunRepository(), new ReservationRepository(),
                new RulesProvider(TestDb.dataSource()), 300, 3, 400);
        CurrentUser u2 = freshUser();
        String d2 = hold(slow, u2, 1);
        long t0 = System.nanoTime();
        ReservationService.ApiResult s = slow.pay(u2, d2, Fixture.key(), upi("slow@addspay"));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(200, s.status(), s.body().toString());
        assertTrue(ms >= 400, "slow bank waited " + ms + " ms");
    }

    @Test
    void sameKeyReplaysADeclineWithoutASecondAttempt() throws Exception {
        CurrentUser u = freshUser();
        String draft = hold(svc, u, 1);
        String key = Fixture.key();
        ReservationService.ApiResult a = svc.pay(u, draft, key, upi("declined@addspay"));
        ReservationService.ApiResult b = svc.pay(u, draft, key, upi("declined@addspay"));
        assertEquals(a, b);
        assertEquals(1, payments(draft, "FAILED"));
    }

    @Test
    void legacyOutcomesAreRecordedToo() throws Exception {
        CurrentUser u = freshUser();
        String draft = hold(svc, u, 1);
        ReservationService.ApiResult ok = svc.pay(u, draft, Fixture.key(), new ReservationService.PayRequest("SUCCESS", null));
        assertEquals(200, ok.status());
        assertEquals("SIMULATED", ok.body().get("payment").get("method").asText());
        CurrentUser u2 = freshUser();
        String d2 = hold(svc, u2, 1);
        ReservationService.ApiResult f = svc.pay(u2, d2, Fixture.key(), new ReservationService.PayRequest("FAILURE", null));
        assertEquals(200, f.status());
        assertEquals("FAILED", f.body().get("state").asText());
        assertEquals(1, payments(d2, "FAILED"));
    }

    @Test
    void notATestValueIsRefusedBeforeAnythingHappens() throws Exception {
        CurrentUser u = freshUser();
        String draft = hold(svc, u, 1);
        ApiException e = assertThrows(ApiException.class, () -> svc.pay(u, draft, Fixture.key(), upi("me@okicici")));
        assertEquals(400, e.status());
        assertEquals("TEST_INSTRUMENT_REQUIRED", e.code());
        assertEquals("PENDING", state(draft));
        assertEquals(0, TestDb.count("SELECT count(*) FROM payments WHERE draft_id = ?::uuid", draft));
    }
}
