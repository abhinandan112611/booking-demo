package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** Phase 8: demo admin service on addsdb_test (token check, summary, Tatkal override, guarded reset). */
class AdminServiceTest {

    @Test
    void tokenIsRequiredAndCheckedAndEmptyTokenDisablesAdmin() {
        AdminService off = new AdminService(TestDb.dataSource(), "");
        assertEquals("ADMIN_DISABLED", assertThrows(ApiException.class, () -> off.requireAdmin("anything")).code());
        AdminService on = new AdminService(TestDb.dataSource(), "t0k3n-for-test");
        assertEquals(403, assertThrows(ApiException.class, () -> on.requireAdmin(null)).status());
        assertEquals(403, assertThrows(ApiException.class, () -> on.requireAdmin("t0k3n-for-tesT")).status());
        on.requireAdmin("t0k3n-for-test");
    }

    @Test
    void summaryOverrideAndResetOnTestDatabase() throws Exception {
        TestDb.reset();
        AdminService admin = new AdminService(TestDb.dataSource(), "x");
        ReservationService res = Fixture.service(300);
        int run = Fixture.runId("ADX04", Fixture.today().plusDays(9));
        CurrentUser u = Fixture.loadUser(701);
        ReservationService.ApiResult h = res.hold(u, Fixture.key(), Fixture.hold("ADX04", run, "SL", "GENERAL", 2, null));
        assertEquals(201, h.status(), h.body().toString());
        assertEquals(200, res.pay(u, h.body().get("draftId").asText(), Fixture.key(),
                new ReservationService.PayRequest("SUCCESS", null)).status());

        Map<String, Object> s = admin.summary();
        assertEquals("addsdb_test", s.get("database"));
        assertEquals(0L, s.get("invariantRows"));
        assertEquals("PASS", s.get("invariant"));
        assertEquals(2L, ((Map<?, ?>) s.get("bookingsByStatus")).get("CONFIRMED"));
        assertEquals(1, admin.recent(5).size());
        assertEquals(TestDb.count("SELECT count(*) FROM train_runs tr JOIN resources r ON r.id = tr.train_id WHERE r.train_no = ?", "ADX04"),
                admin.runs("ADX04").size());

        assertEquals(run, admin.openTatkal(run, 15).get("runId"));
        assertEquals(1, TestDb.count("SELECT count(*) FROM tatkal_demo_override WHERE run_id = ? AND open_until > now()", run));
        assertEquals(400, assertThrows(ApiException.class, () -> admin.openTatkal(run, 0)).status());
        assertEquals(404, assertThrows(ApiException.class, () -> admin.openTatkal(999999, 10)).status());

        assertEquals(true, admin.reset().get("reset"));
        assertEquals(0, TestDb.count("SELECT count(*) FROM bookings"));
        assertEquals(0, TestDb.count("SELECT count(*) FROM slots WHERE status <> 'AVAILABLE' OR held_until IS NOT NULL"));
    }
}
