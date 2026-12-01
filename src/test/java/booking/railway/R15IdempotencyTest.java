package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * R15: double click / network retry. 20 identical hold requests with ONE Idempotency-Key, released together,
 * then 20 identical pay requests with ONE key. Expected: exactly one draft, exactly one reservation, and all
 * responses identical (status and body).
 */
class R15IdempotencyTest {

    private static <T> List<T> burst(int n, java.util.concurrent.Callable<T> call) throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<T>> fs = new ArrayList<>();
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < n; i++) {
                fs.add(ex.submit(() -> {
                    gate.await();
                    return call.call();
                }));
            }
            gate.countDown();
        }
        List<T> out = new ArrayList<>();
        for (Future<T> f : fs) {
            out.add(f.get());
        }
        return out;
    }

    @Test
    void parallelRequestsWithOneKeyActOnce() throws Exception {
        TestDb.reset();
        ReservationService svc = Fixture.service(300);
        int run = Fixture.runId("ADX05", Fixture.today().plusDays(17));
        CurrentUser u = Fixture.loadUser(401);
        ReservationService.HoldRequest req = Fixture.hold("ADX05", run, "3A", "GENERAL", 2, null);
        try (Evidence ev = new Evidence("r15-idempotency")) {
            ev.log("R15 idempotency: 20 parallel holds with one key, then 20 parallel pays with one key; run=" + run + " 3A GENERAL n=2");
            String holdKey = Fixture.key();
            List<ReservationService.ApiResult> holds = burst(20, () -> svc.hold(u, holdKey, req));
            Set<ReservationService.ApiResult> distinctHolds = new HashSet<>(holds);
            long drafts = TestDb.count("SELECT count(*) FROM booking_drafts WHERE user_id = ?", u.id());
            long heldSlots = TestDb.count("SELECT count(*) FROM slots WHERE held_by = ? AND held_until > now()", u.id());
            ev.log("holds: responses=" + holds.size() + " distinct=" + distinctHolds.size() + " status=" + holds.get(0).status()
                    + " drafts=" + drafts + " berths held by user=" + heldSlots);

            String draft = holds.get(0).body().get("draftId").asText();
            String payKey = Fixture.key();
            List<ReservationService.ApiResult> pays = burst(20,
                    () -> svc.pay(u, draft, payKey, new ReservationService.PayRequest("SUCCESS", null)));
            Set<ReservationService.ApiResult> distinctPays = new HashSet<>(pays);
            long reservations = TestDb.count("SELECT count(*) FROM reservations WHERE user_id = ?", u.id());
            long bookings = TestDb.count("SELECT count(*) FROM bookings WHERE user_id = ? AND status = 'CONFIRMED'", u.id());
            ev.log("pays: responses=" + pays.size() + " distinct=" + distinctPays.size() + " status=" + pays.get(0).status()
                    + " pnr=" + pays.get(0).body().get("pnr") + " reservations=" + reservations + " confirmed bookings=" + bookings);
            boolean pass = distinctHolds.size() == 1 && holds.get(0).status() == 201 && drafts == 1 && heldSlots == 2
                    && distinctPays.size() == 1 && pays.get(0).status() == 200 && reservations == 1 && bookings == 2;
            ev.finish(TestDb.doubleBookedSlots(), pass, "one draft, one reservation, identical responses");
            assertEquals(1, distinctHolds.size());
            assertEquals(201, holds.get(0).status());
            assertEquals(1, drafts);
            assertEquals(2, heldSlots);
            assertEquals(1, distinctPays.size());
            assertEquals(200, pays.get(0).status());
            assertEquals(1, reservations);
            assertEquals(2, bookings);
        }
    }
}
