package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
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
 * R11: multi-passenger hold contention. 30 users released together by a start gate each ask for 3 berths
 * of 2A GENERAL on one run (34 free; demand 90). Expected: no berth held twice, held berths <= free berths,
 * every success holds exactly 3, every other request UNAVAILABLE (409); spurious UNAVAILABLE counted.
 */
class R11HoldContentionTest {

    @Test
    void multiPassengerHoldContention() throws Exception {
        TestDb.reset();
        ReservationService svc = Fixture.service(300);
        int run = Fixture.runId("ADX03", Fixture.today().plusDays(15));
        int users = 30;
        int perRequest = 3;
        long free = Fixture.free(run, "2A", "GENERAL");
        try (Evidence ev = new Evidence("r11-hold-contention")) {
            ev.log("R11 multi-passenger hold contention: run=" + run + " class=2A quota=GENERAL free=" + free
                    + " users=" + users + " berths_per_request=" + perRequest + " (start-gated virtual threads, pool 20)");
            List<CurrentUser> us = new ArrayList<>();
            for (int k = 1; k <= users; k++) {
                us.add(Fixture.loadUser(200 + k));
            }
            ReservationService.HoldRequest req = Fixture.hold("ADX03", run, "2A", "GENERAL", perRequest, null);
            CountDownLatch gate = new CountDownLatch(1);
            List<Future<ReservationService.ApiResult>> fs = new ArrayList<>();
            try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                for (CurrentUser u : us) {
                    fs.add(ex.submit(() -> {
                        gate.await();
                        return svc.hold(u, Fixture.key(), req);
                    }));
                }
                gate.countDown();
            }
            int held = 0;
            int unavailable = 0;
            int other = 0;
            Set<String> berths = new HashSet<>();
            int berthCount = 0;
            for (Future<ReservationService.ApiResult> f : fs) {
                ReservationService.ApiResult r;
                try {
                    r = f.get();
                } catch (Exception e) {
                    other++;
                    ev.log("other: " + e.getCause());
                    continue;
                }
                if (r.status() == 201) {
                    held++;
                    JsonNode b = r.body().get("berths");
                    assertEquals(perRequest, b.size(), "every success holds exactly n");
                    for (JsonNode x : b) {
                        berths.add(x.get("coach").asText() + "-" + x.get("berth").asInt());
                        berthCount++;
                    }
                } else if (r.status() == 409) {
                    unavailable++;
                } else {
                    other++;
                }
            }
            long heldInDb = TestDb.count("SELECT count(*) FROM slots WHERE run_id = ? AND class_code = '2A' AND quota = 'GENERAL' "
                    + "AND status = 'AVAILABLE' AND held_until > now()", run);
            long remaining = free - heldInDb;
            int spurious = remaining >= perRequest ? unavailable : 0;
            ev.log("held_requests=" + held + " unavailable_409=" + unavailable + " other=" + other);
            ev.log("berths returned=" + berthCount + " distinct=" + berths.size() + " held in DB=" + heldInDb
                    + " free before=" + free + " left free=" + remaining);
            ev.log("spurious UNAVAILABLE (refused while >= " + perRequest + " berths were still free at the end)=" + spurious
                    + (spurious > 0 ? " - expected with SKIP LOCKED: a request skips rows another request has locked at that instant" : ""));
            boolean pass = other == 0 && berthCount == berths.size() && heldInDb == (long) held * perRequest
                    && heldInDb <= free && held + unavailable == users;
            ev.finish(TestDb.doubleBookedSlots(), pass,
                    "no berth held twice, every success holds exactly " + perRequest + ", held <= free");
            assertEquals(0, other);
            assertEquals(berthCount, berths.size(), "no berth held twice");
            assertEquals((long) held * perRequest, heldInDb);
            assertTrue(heldInDb <= free);
            assertEquals(users, held + unavailable);
            assertTrue(held >= 1);
        }
    }
}
