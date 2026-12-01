package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import booking.railway.BookingValidator.SeatChoice;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * R20 (Step 12a): two sessions pick the same berth at the same instant (start gate, virtual threads).
 * Part A: 20 rounds, both users choose the same single berth. Part B: 10 rounds of overlapping sets
 * (user 1 picks {k, k+1}, user 2 picks {k+1, k+2}). Expected every round: exactly one 201, the other 409
 * SEAT_TAKEN holding nothing (all-or-nothing); the winners of the first rounds pay; invariant 0.
 */
class R20SeatRaceTest {

    @Test
    void twoUsersPickTheSameBerth() throws Exception {
        TestDb.reset();
        ReservationService svc = Fixture.service(300);
        int run = Fixture.runId("ADX02", Fixture.today().plusDays(13));
        CurrentUser u1 = Fixture.loadUser(451);
        CurrentUser u2 = Fixture.loadUser(452);
        try (Evidence ev = new Evidence("r20-seat-race")) {
            ev.log("R20 chosen-berth race: run=" + run + " (ADX02, today+13) class=SL quota=GENERAL users=" + u1.id() + "," + u2.id()
                    + " (start-gated virtual threads, pool 20, engine HOLD per chosen berth in ascending slot id)");
            int okRounds = 0;
            int paid = 0;
            int other = 0;
            for (int round = 1; round <= 30; round++) {
                boolean single = round <= 20;
                String coach = single ? "S1" : "S2";
                List<SeatChoice> pick1;
                List<SeatChoice> pick2;
                if (single) {
                    pick1 = List.of(new SeatChoice(coach, round));
                    pick2 = pick1;
                } else {
                    int k = (round - 21) * 4 + 1;
                    pick1 = List.of(new SeatChoice(coach, k), new SeatChoice(coach, k + 1));
                    pick2 = List.of(new SeatChoice(coach, k + 1), new SeatChoice(coach, k + 2));
                }
                ReservationService.ApiResult[] r = race(svc, run, u1, pick1, u2, pick2);
                int wins = 0;
                int taken = 0;
                int winner = -1;
                for (int i = 0; i < 2; i++) {
                    if (r[i] == null) {
                        other++;
                    } else if (r[i].status() == 201) {
                        wins++;
                        winner = i;
                    } else if (r[i].status() == 409 && "SEAT_TAKEN".equals(r[i].body().get("error").asText())) {
                        taken++;
                    } else {
                        other++;
                    }
                }
                CurrentUser loser = winner == 0 ? u2 : u1;
                // Only this round's berths: the loser may still hold unpaid berths it won in earlier rounds.
                long loserHeld = 0;
                for (SeatChoice s : winner == 0 ? pick2 : pick1) {
                    loserHeld += TestDb.count("SELECT count(*) FROM slots WHERE run_id = ? AND held_by = ? AND held_until > now() "
                            + "AND coach_no = ? AND berth_no = ?", run, loser.id(), coach, s.berth());
                }
                long winnerHeldNow = 0;
                if (winner >= 0) {
                    for (SeatChoice s : winner == 0 ? pick1 : pick2) {
                        winnerHeldNow += TestDb.count("SELECT count(*) FROM slots WHERE run_id = ? AND held_by = ? "
                                + "AND held_until > now() AND coach_no = ? AND berth_no = ?", run, (winner == 0 ? u1 : u2).id(),
                                coach, s.berth());
                    }
                }
                boolean ok = wins == 1 && taken == 1 && loserHeld == 0 && winnerHeldNow == (winner == 0 ? pick1 : pick2).size();
                if (ok) {
                    okRounds++;
                }
                String payText = "";
                if (ok && (round <= 3 || round == 21)) {
                    ReservationService.ApiResult p = svc.pay(winner == 0 ? u1 : u2, r[winner].body().get("draftId").asText(),
                            Fixture.key(), new ReservationService.PayRequest("SUCCESS", null));
                    payText = " pay=" + p.status() + (p.status() == 200 ? " pnr=" + p.body().get("pnr").asText() : "");
                    if (p.status() == 200) {
                        paid++;
                    }
                }
                ev.log("round " + round + (single ? " same berth " : " overlapping sets ") + describe(pick1) + " vs " + describe(pick2)
                        + ": user1=" + status(r[0]) + " user2=" + status(r[1]) + " winner=user" + (winner + 1)
                        + " loser_holds_left=" + loserHeld + payText + (ok ? " OK" : " MISMATCH"));
            }
            int invariant = TestDb.doubleBookedSlots();
            ev.log("rounds_ok=" + okRounds + "/30 other=" + other + " paid=" + paid + " (rounds 1-3 and 21)");
            boolean pass = okRounds == 30 && other == 0 && paid == 4;
            ev.finish(invariant, pass, "every round exactly one winner, the other 409 SEAT_TAKEN with no partial hold");
            assertEquals(30, okRounds);
            assertEquals(0, other);
            assertEquals(4, paid);
            assertEquals(0, invariant);
        }
    }

    private static ReservationService.ApiResult[] race(ReservationService svc, int run, CurrentUser u1, List<SeatChoice> p1,
                                                       CurrentUser u2, List<SeatChoice> p2) throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<ReservationService.ApiResult>> fs = new ArrayList<>();
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            fs.add(ex.submit(() -> {
                gate.await();
                return svc.hold(u1, Fixture.key(), req(run, p1));
            }));
            fs.add(ex.submit(() -> {
                gate.await();
                return svc.hold(u2, Fixture.key(), req(run, p2));
            }));
            gate.countDown();
        }
        ReservationService.ApiResult[] out = new ReservationService.ApiResult[2];
        for (int i = 0; i < 2; i++) {
            try {
                out[i] = fs.get(i).get();
            } catch (Exception e) {
                out[i] = null;
            }
        }
        return out;
    }

    private static ReservationService.HoldRequest req(int run, List<SeatChoice> seats) throws Exception {
        ReservationService.HoldRequest b = Fixture.hold("ADX02", run, "SL", "GENERAL", seats.size(), null);
        return new ReservationService.HoldRequest(b.runId(), b.classCode(), b.quota(), b.from(), b.to(), b.passengers(), seats);
    }

    private static String describe(List<SeatChoice> seats) {
        return "{" + String.join(",", seats.stream().map(s -> s.coach() + "-" + s.berth()).toList()) + "}";
    }

    private static String status(ReservationService.ApiResult r) {
        if (r == null) {
            return "EXCEPTION";
        }
        return r.status() + (r.body().has("error") ? " " + r.body().get("error").asText() : "");
    }
}
