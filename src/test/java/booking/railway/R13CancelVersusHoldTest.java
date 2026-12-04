package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * R13: cancel versus new holds on the same berth at the same moment. 1A GENERAL on one run is filled (24 of 24
 * berths booked); the owner of one berth cancels while 10 other users, released by the same start gate,
 * try to hold one 1A berth. Only the freed berth can be taken. Repeated 5 times (the winner, or a later
 * rebooker, becomes the next owner). Expected: invariant 0 rows every round, at most one hold per round,
 * every cancelled row kept, rebooking allowed.
 */
class R13CancelVersusHoldTest {

    @Test
    void cancelRacesNewHolds() throws Exception {
        TestDb.reset();
        ReservationService res = Fixture.service(300);
        CancellationService cancel = new CancellationService(TestDb.dataSource(), new RunRepository(),
                new ReservationRepository(), new RulesProvider(TestDb.dataSource()), 3);
        int run = Fixture.runId("ADX07", Fixture.today().plusDays(19));
        try (Evidence ev = new Evidence("r13-cancel-vs-hold")) {
            // Fill 1A: 23 berths for filler users (6+6+6+5) and 1 for the first owner.
            int[] sizes = {6, 6, 6, 5};
            for (int i = 0; i < sizes.length; i++) {
                book(res, Fixture.loadUser(601 + i), Fixture.hold("ADX07", run, "1A", "GENERAL", sizes[i], null));
            }
            CurrentUser owner = Fixture.loadUser(610);
            String pnr = book(res, owner, Fixture.hold("ADX07", run, "1A", "GENERAL", 1, null));
            ev.log("R13 cancel vs hold: run=" + run + " 1A GENERAL, 24 of 24 booked, free=" + Fixture.free(run, "1A", "GENERAL"));
            boolean pass = true;
            int nextUser = 620;
            for (int round = 1; round <= 5; round++) {
                final CurrentUser o = owner;
                final String p = pnr;
                List<CurrentUser> racers = new ArrayList<>();
                for (int k = 0; k < 10; k++) {
                    racers.add(Fixture.loadUser(nextUser++));
                }
                CountDownLatch gate = new CountDownLatch(1);
                Future<String> cancelF;
                List<Future<ReservationService.ApiResult>> holds = new ArrayList<>();
                try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                    cancelF = ex.submit(() -> {
                        gate.await();
                        return (String) cancel.cancel(o, p, null).get("reservationStatus");
                    });
                    for (CurrentUser r : racers) {
                        holds.add(ex.submit(() -> {
                            gate.await();
                            return res.hold(r, Fixture.key(), Fixture.hold("ADX07", run, "1A", "GENERAL", 1, null));
                        }));
                    }
                    gate.countDown();
                }
                String cancelStatus = cancelF.get();
                CurrentUser winner = null;
                ReservationService.ApiResult winHold = null;
                int held = 0;
                int refused = 0;
                for (int k = 0; k < holds.size(); k++) {
                    ReservationService.ApiResult r = holds.get(k).get();
                    if (r.status() == 201) {
                        held++;
                        winner = racers.get(k);
                        winHold = r;
                    } else if (r.status() == 409) {
                        refused++;
                    }
                }
                String how;
                if (winner == null) {
                    // Every racer ran before the cancel committed: rebook now (allowed by the partial index).
                    winner = Fixture.loadUser(nextUser++);
                    winHold = res.hold(winner, Fixture.key(), Fixture.hold("ADX07", run, "1A", "GENERAL", 1, null));
                    how = "no racer got it (all before the cancel commit); rebooked afterwards: hold=" + winHold.status();
                } else {
                    how = "racer user_id=" + winner.id() + " got the freed berth";
                }
                ReservationService.ApiResult paid = res.pay(winner, winHold.body().get("draftId").asText(), Fixture.key(),
                        new ReservationService.PayRequest("SUCCESS", null));
                int dbl = TestDb.doubleBookedSlots();
                ev.log("round " + round + ": cancel=" + cancelStatus + " holds 201=" + held + " 409=" + refused + "; " + how
                        + "; pay=" + paid.status() + "; invariant rows=" + dbl);
                pass &= "CANCELLED".equals(cancelStatus) && held <= 1 && held + refused == 10 && paid.status() == 200 && dbl == 0;
                assertTrue(held <= 1);
                assertEquals(0, dbl);
                owner = winner;
                pnr = paid.body().get("pnr").asText();
            }
            long cancelledRows = TestDb.count("SELECT count(*) FROM bookings b JOIN reservations r ON r.id = b.reservation_id "
                    + "WHERE r.run_id = ? AND b.status = 'CANCELLED'", run);
            long confirmed1A = TestDb.count("SELECT count(*) FROM bookings b JOIN slots s ON s.id = b.slot_id "
                    + "WHERE s.run_id = ? AND s.class_code = '1A' AND b.status = 'CONFIRMED'", run);
            ev.log("cancelled rows kept=" + cancelledRows + " (expected 5); confirmed 1A bookings=" + confirmed1A + " (expected 24)");
            pass &= cancelledRows == 5 && confirmed1A == 24;
            ev.finish(TestDb.doubleBookedSlots(), pass, "cancel vs hold: at most one new holder per round, history kept, rebook allowed");
            assertEquals(5, cancelledRows);
            assertEquals(24, confirmed1A);
        }
    }

    private static String book(ReservationService res, CurrentUser u, ReservationService.HoldRequest req) throws Exception {
        ReservationService.ApiResult h = res.hold(u, Fixture.key(), req);
        assertEquals(201, h.status(), h.body().toString());
        ReservationService.ApiResult p = res.pay(u, h.body().get("draftId").asText(), Fixture.key(),
                new ReservationService.PayRequest("SUCCESS", null));
        assertEquals(200, p.status(), p.body().toString());
        return p.body().get("pnr").asText();
    }
}
