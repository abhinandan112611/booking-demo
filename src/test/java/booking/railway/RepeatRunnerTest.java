package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import booking.BookingService;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * Repeat-runner (Master Prompt 13.4): runs compact versions of the concurrency scenarios R11, R12 (small),
 * R13, R15 and R16 many times on addsdb_test, with a reset before every iteration, and logs the pass count
 * per scenario and the invariant after every iteration. Opt-in: -Dadds.repeat=100. Service layer, not HTTP.
 */
class RepeatRunnerTest {

    private static final BookingService ENGINE = new BookingService();

    private static <T> List<T> gate(List<Callable<T>> tasks) throws Exception {
        CountDownLatch g = new CountDownLatch(1);
        List<Future<T>> fs = new ArrayList<>();
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Callable<T> t : tasks) {
                fs.add(ex.submit(() -> {
                    g.await();
                    return t.call();
                }));
            }
            g.countDown();
        }
        List<T> out = new ArrayList<>();
        for (Future<T> f : fs) {
            out.add(f.get());
        }
        return out;
    }

    @Test
    void repeatConcurrencyScenarios() throws Exception {
        Integer runs = Integer.getInteger("adds.repeat");
        assumeTrue(runs != null, "repeat-runner runs only with -Dadds.repeat=N");
        TestDb.reset();
        List<CurrentUser> users = LoadScenariosTest.loadUsers(400);
        int r11Run = Fixture.runId("ADX03", Fixture.today().plusDays(16));
        int r12Run = Fixture.runId("ADX02", Fixture.today().plusDays(12));
        int r13Run = Fixture.runId("ADX07", Fixture.today().plusDays(19));
        int r15Run = Fixture.runId("ADX01", Fixture.today().plusDays(10));
        String[] ep2 = Fixture.endpoints("ADX02");
        int[] two;
        try (Connection c = TestDb.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT id FROM slots WHERE run_id = ? AND class_code = 'SL' ORDER BY id LIMIT 2")) {
            ps.setInt(1, Fixture.runId("ADX06", Fixture.today().plusDays(18)));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                int a = rs.getInt(1);
                rs.next();
                two = new int[] {a, rs.getInt(1)};
            }
        }
        Map<String, Integer> pass = new LinkedHashMap<>();
        for (String s : new String[] {"R11", "R12", "R13", "R15", "R16"}) {
            pass.put(s, 0);
        }
        int invariantZero = 0;
        try (Evidence ev = new Evidence("repeat-runner-" + runs); HikariDataSource pool = TestDb.create(30, 30000)) {
            ReservationService res = LoadScenariosTest.service(pool);
            CancellationService cancel = new CancellationService(pool, new RunRepository(), new ReservationRepository(),
                    new RulesProvider(pool), 3);
            ev.log("Repeat-runner: " + runs + " iterations; each iteration resets addsdb_test, then runs R11 (30 users x 3 berths "
                    + "of 1A, 24 free), R12 (200 users x 1 Tatkal SL berth, M=126, all holders pay), R13 (cancel vs 10 holds on a "
                    + "full 1A), R15 (10 parallel holds + 10 parallel pays with one key each), R16 (opposite-order pair through "
                    + "lockSlotsInOrder). Pool 30, connection timeout 30000 ms. Service layer.");
            long t0 = System.nanoTime();
            for (int it = 1; it <= runs; it++) {
                TestDb.reset();
                Fixture.openTatkal(r12Run, 30);
                StringBuilder line = new StringBuilder("iteration " + it + ":");

                // R11: 30 users x 3 berths of 1A GENERAL (24 free) -> exactly 8 holders, no berth twice
                List<Callable<ReservationService.ApiResult>> t11 = new ArrayList<>();
                for (int k = 0; k < 30; k++) {
                    CurrentUser u = users.get(k);
                    t11.add(() -> res.hold(u, Fixture.key(), Fixture.hold("ADX03", r11Run, "1A", "GENERAL", 3, null)));
                }
                List<ReservationService.ApiResult> r11 = gate(t11);
                int held11 = 0;
                int refused11 = 0;
                Set<String> berths = new HashSet<>();
                int berthCount = 0;
                for (ReservationService.ApiResult r : r11) {
                    if (r.status() == 201) {
                        held11++;
                        for (var b : r.body().get("berths")) {
                            berths.add(b.get("coach").asText() + "/" + b.get("berth").asInt());
                            berthCount++;
                        }
                    } else if (r.status() == 409) {
                        refused11++;
                    }
                }
                boolean ok11 = held11 == 8 && refused11 == 22 && berths.size() == berthCount && berthCount == 24;
                line.append(" R11 held=").append(held11).append(ok11 ? " ok" : " FAIL");

                // R12 small: 200 users x 1 Tatkal SL berth (126), every holder pays -> 126 confirmed
                List<Callable<String>> t12 = new ArrayList<>();
                for (int k = 30; k < 230; k++) {
                    CurrentUser u = users.get(k);
                    t12.add(() -> {
                        ReservationService.ApiResult h = res.hold(u, Fixture.key(),
                                new ReservationService.HoldRequest(r12Run, "SL", "TATKAL", ep2[0], ep2[1], Fixture.passengers(1, null)));
                        if (h.status() != 201) {
                            return String.valueOf(h.status());
                        }
                        ReservationService.ApiResult p = res.pay(u, h.body().get("draftId").asText(), Fixture.key(),
                                new ReservationService.PayRequest("SUCCESS", ReservationService.DEMO_OTP));
                        return p.status() == 200 ? "C" : "pay" + p.status();
                    });
                }
                List<String> r12 = gate(t12);
                long conf12 = r12.stream().filter("C"::equals).count();
                long rej12 = r12.stream().filter("409"::equals).count();
                boolean ok12 = conf12 == 126 && rej12 == 74;
                line.append(" R12 confirmed=").append(conf12).append(ok12 ? " ok" : " FAIL(" + r12.stream().distinct().toList() + ")");

                // R13: fill 1A (6+6+6+5+1), owner cancels while 10 users hold 1 berth
                int[] sizes = {6, 6, 6, 5, 1};
                String ownerPnr = null;
                CurrentUser owner = null;
                for (int i = 0; i < sizes.length; i++) {
                    CurrentUser u = users.get(230 + i);
                    ReservationService.ApiResult h = res.hold(u, Fixture.key(), Fixture.hold("ADX07", r13Run, "1A", "GENERAL", sizes[i], null));
                    ReservationService.ApiResult p = res.pay(u, h.body().get("draftId").asText(), Fixture.key(),
                            new ReservationService.PayRequest("SUCCESS", null));
                    owner = u;
                    ownerPnr = p.body().get("pnr").asText();
                }
                final CurrentUser o = owner;
                final String op = ownerPnr;
                List<Callable<Integer>> t13 = new ArrayList<>();
                t13.add(() -> "CANCELLED".equals(cancel.cancel(o, op, null).get("reservationStatus")) ? -1 : -2);
                for (int k = 240; k < 250; k++) {
                    CurrentUser u = users.get(k);
                    t13.add(() -> res.hold(u, Fixture.key(), Fixture.hold("ADX07", r13Run, "1A", "GENERAL", 1, null)).status());
                }
                List<Integer> r13 = gate(t13);
                long held13 = r13.stream().filter(x -> x == 201).count();
                long refused13 = r13.stream().filter(x -> x == 409).count();
                long kept = TestDb.count("SELECT count(*) FROM bookings b JOIN reservations r ON r.id = b.reservation_id "
                        + "WHERE r.pnr = ? AND b.status = 'CANCELLED'", op);
                boolean ok13 = r13.get(0) == -1 && held13 <= 1 && held13 + refused13 == 10 && kept == 1;
                line.append(" R13 cancel+held=").append(held13).append(ok13 ? " ok" : " FAIL");

                // R15: 10 parallel identical holds (one key), then 10 parallel identical pays (one key)
                CurrentUser u15 = users.get(260);
                String hk = Fixture.key();
                List<Callable<String>> t15 = new ArrayList<>();
                for (int k = 0; k < 10; k++) {
                    t15.add(() -> {
                        ReservationService.ApiResult r = res.hold(u15, hk, Fixture.hold(r15Run, "SL", "GENERAL", 2, null));
                        return r.status() + " " + r.body();
                    });
                }
                List<String> h15 = gate(t15);
                boolean holdsSame = h15.stream().distinct().count() == 1 && h15.get(0).startsWith("201");
                String draft = holdsSame ? h15.get(0).replaceAll(".*\"draftId\":\"([0-9a-f-]+)\".*", "$1") : null;
                boolean ok15 = false;
                if (draft != null) {
                    String pk = Fixture.key();
                    List<Callable<String>> p15 = new ArrayList<>();
                    for (int k = 0; k < 10; k++) {
                        p15.add(() -> {
                            ReservationService.ApiResult r = res.pay(u15, draft, pk, new ReservationService.PayRequest("SUCCESS", null));
                            return r.status() + " " + r.body();
                        });
                    }
                    List<String> pays = gate(p15);
                    long resv = TestDb.count("SELECT count(*) FROM reservations WHERE user_id = ?", u15.id());
                    long drafts = TestDb.count("SELECT count(*) FROM booking_drafts WHERE user_id = ?", u15.id());
                    ok15 = pays.stream().distinct().count() == 1 && pays.get(0).startsWith("200") && resv == 1 && drafts == 1;
                }
                line.append(" R15 ").append(ok15 ? "ok" : "FAIL");

                // R16: opposite-order pair through the engine helper -> both commit
                List<Callable<String>> t16 = new ArrayList<>();
                for (int[] order : new int[][] {{two[0], two[1]}, {two[1], two[0]}}) {
                    t16.add(() -> {
                        try (Connection c = pool.getConnection()) {
                            c.setAutoCommit(false);
                            try {
                                ENGINE.lockSlotsInOrder(c, order[0], order[1]);
                                Thread.sleep(20);
                                c.commit();
                                return "OK";
                            } catch (java.sql.SQLException e) {
                                c.rollback();
                                return e.getSQLState();
                            } finally {
                                c.setAutoCommit(true);
                            }
                        }
                    });
                }
                List<String> r16 = gate(t16);
                boolean ok16 = r16.equals(List.of("OK", "OK"));
                line.append(" R16 ").append(ok16 ? "ok" : "FAIL " + r16);

                int dbl = TestDb.doubleBookedSlots();
                if (dbl == 0) {
                    invariantZero++;
                }
                line.append(" | invariant rows=").append(dbl);
                if (ok11) pass.merge("R11", 1, Integer::sum);
                if (ok12) pass.merge("R12", 1, Integer::sum);
                if (ok13) pass.merge("R13", 1, Integer::sum);
                if (ok15) pass.merge("R15", 1, Integer::sum);
                if (ok16) pass.merge("R16", 1, Integer::sum);
                ev.log(line.toString());
            }
            long durS = (System.nanoTime() - t0) / 1_000_000_000L;
            ev.log("pass counts over " + runs + " iterations: " + pass + "; iterations with invariant 0 rows: " + invariantZero
                    + " of " + runs + "; total " + durS + " s");
            boolean all = pass.values().stream().allMatch(v -> v.equals(runs)) && invariantZero == runs;
            ev.finish(TestDb.doubleBookedSlots(), all, runs + " runs per scenario: " + pass + ", zero double bookings in "
                    + invariantZero + " of " + runs + " iterations (measured)");
            assertEquals(runs, invariantZero);
            for (var e : pass.entrySet()) {
                assertEquals(runs, e.getValue(), e.getKey() + " pass count");
            }
        }
    }
}
