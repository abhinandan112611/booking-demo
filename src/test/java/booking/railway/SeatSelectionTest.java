package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import booking.railway.BookingValidator.SeatChoice;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Step 12a: chosen berths on addsdb_test (one thread). Server-side checks (400), the engine HOLD for
 * every chosen berth, all-or-nothing when one of them is taken (409, no partial hold), and the chosen
 * berths ending up on the confirmed bookings in passenger order.
 */
class SeatSelectionTest {

    private static ReservationService svc;
    private static SearchService search;
    private static int run;   // ADX02, 12 days ahead: General open

    @BeforeAll
    static void setUp() throws Exception {
        TestDb.reset();
        svc = Fixture.service(300);
        search = new SearchService(TestDb.dataSource(), new RunRepository(), new RulesProvider(TestDb.dataSource()));
        run = Fixture.runId("ADX02", Fixture.today().plusDays(12));
    }

    private static ReservationService.HoldRequest req(String cls, String quota, int n, List<SeatChoice> seats)
            throws Exception {
        ReservationService.HoldRequest base = Fixture.hold("ADX02", run, cls, quota, n, null);
        return new ReservationService.HoldRequest(base.runId(), base.classCode(), base.quota(), base.from(), base.to(),
                base.passengers(), seats);
    }

    private static SeatChoice s(String coach, int berth) {
        return new SeatChoice(coach, berth);
    }

    private static long heldBy(int userId) throws Exception {
        return TestDb.count("SELECT count(*) FROM slots WHERE run_id = ? AND held_by = ? AND held_until > now()", run, userId);
    }

    private static boolean free(String cls, String coach, int berth) throws Exception {
        return TestDb.count("SELECT count(*) FROM slots WHERE run_id = ? AND class_code = ? AND coach_no = ? AND berth_no = ? "
                + "AND status = 'AVAILABLE' AND (held_until IS NULL OR held_until < now())", run, cls, coach, berth) == 1;
    }

    @Test
    void chosenBerthsAreHeldAndBookedInPassengerOrder() throws Exception {
        CurrentUser u = Fixture.loadUser(401);
        // Deliberately not in ascending order: passenger 0 gets S2-10, passenger 1 gets S1-7.
        ReservationService.ApiResult h = svc.hold(u, Fixture.key(), req("SL", "GENERAL", 2, List.of(s("S2", 10), s("S1", 7))));
        assertEquals(201, h.status(), h.body().toString());
        JsonNode b = h.body().get("berths");
        assertEquals("S2", b.get(0).get("coach").asText());
        assertEquals(10, b.get(0).get("berth").asInt());
        assertEquals("S1", b.get(1).get("coach").asText());
        assertEquals(7, b.get(1).get("berth").asInt());
        assertEquals(2, heldBy(u.id()));

        ReservationService.ApiResult p = svc.pay(u, h.body().get("draftId").asText(), Fixture.key(),
                new ReservationService.PayRequest("SUCCESS", null));
        assertEquals(200, p.status(), p.body().toString());
        Map<String, Object> view = svc.byPnr(u, p.body().get("pnr").asText());
        List<?> ps = (List<?>) view.get("passengers");
        Map<?, ?> p0 = (Map<?, ?>) ps.get(0);
        Map<?, ?> p1 = (Map<?, ?>) ps.get(1);
        assertEquals("Asha Rao", p0.get("name"));
        assertEquals("S2-10", p0.get("coach") + "-" + p0.get("berth"));
        assertEquals("Ravi Kumar", p1.get("name"));
        assertEquals("S1-7", p1.get("coach") + "-" + p1.get("berth"));
        assertEquals(0, TestDb.doubleBookedSlots());
    }

    @Test
    void berthsOutsideThisRunClassOrQuotaAreRejectedWith400() throws Exception {
        CurrentUser u = Fixture.loadUser(402);
        long freeBefore = Fixture.free(run, "SL", "GENERAL");
        // S1-60 is a Tatkal berth; B1 is a 3A coach; S1-99 does not exist.
        for (List<SeatChoice> bad : List.of(List.of(s("S1", 60)), List.of(s("B1", 5)), List.of(s("S1", 99)), List.of(s("S9", 1)))) {
            ApiException e = assertThrows(ApiException.class, () -> svc.hold(u, Fixture.key(), req("SL", "GENERAL", 1, bad)));
            assertEquals(400, e.status());
            assertEquals("SEAT_INVALID", e.code());
        }
        // Shape errors are 400 VALIDATION_FAILED before any database work.
        for (List<SeatChoice> bad : List.of(List.of(s("S1", 1)), List.of(s("S1", 1), s("S1", 1)), List.of(s("s1", 1), s("S1", 2)))) {
            ApiException e = assertThrows(ApiException.class, () -> svc.hold(u, Fixture.key(), req("SL", "GENERAL", 2, bad)));
            assertEquals(400, e.status());
            assertEquals("VALIDATION_FAILED", e.code());
        }
        assertEquals(0, heldBy(u.id()));
        assertEquals(freeBefore, Fixture.free(run, "SL", "GENERAL"));
    }

    @Test
    void oneTakenBerthInTheSetMeansNoPartialHolds() throws Exception {
        CurrentUser first = Fixture.loadUser(403);
        CurrentUser second = Fixture.loadUser(404);
        assertEquals(201, svc.hold(first, Fixture.key(), req("SL", "GENERAL", 1, List.of(s("S3", 5)))).status());
        long freeBefore = Fixture.free(run, "SL", "GENERAL");
        long draftsBefore = TestDb.count("SELECT count(*) FROM booking_drafts WHERE user_id = ?", second.id());

        // S3-3 and S3-4 are free and have LOWER slot ids than S3-5, so they are held first and must be undone.
        String key = Fixture.key();
        ReservationService.ApiResult r = svc.hold(second, key, req("SL", "GENERAL", 3, List.of(s("S3", 3), s("S3", 4), s("S3", 5))));
        assertEquals(409, r.status(), r.body().toString());
        assertEquals("SEAT_TAKEN", r.body().get("error").asText());
        assertEquals("S3", r.body().get("taken").get(0).get("coach").asText());
        assertEquals(5, r.body().get("taken").get(0).get("berth").asInt());
        assertEquals(0, heldBy(second.id()), "no partial hold remains");
        assertTrue(free("SL", "S3", 3));
        assertTrue(free("SL", "S3", 4));
        assertEquals(freeBefore, Fixture.free(run, "SL", "GENERAL"));
        assertEquals(draftsBefore, TestDb.count("SELECT count(*) FROM booking_drafts WHERE user_id = ?", second.id()));
        // Same key = same answer (idempotent replay of the 409).
        ReservationService.ApiResult again = svc.hold(second, key, req("SL", "GENERAL", 3, List.of(s("S3", 3), s("S3", 4), s("S3", 5))));
        assertEquals(409, again.status());
        assertEquals(r.body(), again.body());
        // A new pick without the taken berth succeeds.
        assertEquals(201, svc.hold(second, Fixture.key(), req("SL", "GENERAL", 3, List.of(s("S3", 3), s("S3", 4), s("S3", 6)))).status());
        assertEquals(3, heldBy(second.id()));
    }

    @Test
    void bookedBerthIsTakenAndExpiredHoldIsFreeAgain() throws Exception {
        CurrentUser u = Fixture.loadUser(405);
        TestDb.exec("UPDATE slots SET status = 'BOOKED' WHERE run_id = ? AND class_code = 'SL' AND coach_no = 'S4' AND berth_no = 1", run);
        ReservationService.ApiResult r = svc.hold(u, Fixture.key(), req("SL", "GENERAL", 1, List.of(s("S4", 1))));
        assertEquals(409, r.status());
        assertEquals("SEAT_TAKEN", r.body().get("error").asText());

        TestDb.exec("UPDATE slots SET held_by = ?, held_until = now() - interval '1 minute' "
                + "WHERE run_id = ? AND class_code = 'SL' AND coach_no = 'S4' AND berth_no = 2", Fixture.loadUser(406).id(), run);
        assertEquals(201, svc.hold(u, Fixture.key(), req("SL", "GENERAL", 1, List.of(s("S4", 2)))).status());
    }

    @Test
    void tatkalBerthsCanBeChosenInTatkalQuota() throws Exception {
        CurrentUser u = Fixture.loadUser(407);   // load users are aadhaar-verified
        Fixture.openTatkal(run, 10);
        ReservationService.ApiResult r = svc.hold(u, Fixture.key(), req("SL", "TATKAL", 1, List.of(s("S5", 60))));
        assertEquals(201, r.status(), r.body().toString());
        assertEquals(60, r.body().get("berths").get(0).get("berth").asInt());
        // A General berth number is not a Tatkal berth.
        ApiException e = assertThrows(ApiException.class, () -> svc.hold(u, Fixture.key(), req("SL", "TATKAL", 1, List.of(s("S5", 10)))));
        assertEquals(400, e.status());
    }

    @Test
    void berthMapShowsTakenAndAvailable() throws Exception {
        CurrentUser u = Fixture.loadUser(408);
        assertEquals(201, svc.hold(u, Fixture.key(), req("2A", "GENERAL", 1, List.of(s("A1", 9)))).status());
        Map<String, Object> m = search.berthMap(run, "2A", "GENERAL");
        List<?> coaches = (List<?>) m.get("coaches");
        assertEquals(1, coaches.size());
        Map<?, ?> a1 = (Map<?, ?>) coaches.get(0);
        assertEquals("A1", a1.get("coach"));
        List<?> berths = (List<?>) a1.get("berths");
        assertEquals(34, berths.size());   // General berths of 2A only (Tatkal 35-48 are not on this map)
        Map<?, ?> b9 = (Map<?, ?>) berths.get(8);
        assertEquals(9, b9.get("berth"));
        assertEquals("TAKEN", b9.get("status"));
        assertEquals("AVAILABLE", ((Map<?, ?>) berths.get(0)).get("status"));
        assertEquals(33, m.get("available"));
        ApiException e = assertThrows(ApiException.class, () -> search.berthMap(run, "CC", "GENERAL"));
        assertEquals(404, e.status());
    }
}
