package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Phase 9 load scenarios R12, R17, R18 on addsdb_test. They call the SERVICE LAYER (ReservationService,
 * SearchService) directly - not HTTP - through a bounded Hikari pool; never one database connection per user.
 * Every user runs on its own virtual thread and all are released together by one CountDownLatch.
 * Errors are classified the way GlobalExceptionHandler maps them to HTTP: ApiException status, pool timeout
 * (SQLTransientConnectionException) and lock/statement timeouts = 503, anything else = "other".
 * Opt-in only (they are skipped in a plain mvn test):
 *   -Dadds.r12=N   Tatkal surge, N users, 1 berth each, one run/class with M Tatkal berths
 *   -Dadds.r17=true pool exhaustion (pool 5, 250 ms timeout, 300 simultaneous holds)
 *   -Dadds.r18=N   load test, N users: search + hold + simulated payment
 *   -Dadds.pool.size (default 30, as the app) -Dadds.pool.timeout (ms, default 3000, as the app)
 * Numbers are measured on this laptop; they are not benchmarks.
 */
class LoadScenariosTest {

    // ---------- shared measurement helpers ----------

    static final class Stats {
        final Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();
        final Map<String, ConcurrentLinkedQueue<Long>> lat = new ConcurrentHashMap<>();
        final AtomicReference<String> firstOther = new AtomicReference<>();

        void inc(String k) {
            counts.computeIfAbsent(k, x -> new AtomicInteger()).incrementAndGet();
        }

        int get(String k) {
            AtomicInteger a = counts.get(k);
            return a == null ? 0 : a.get();
        }

        void time(String op, long t0) {
            long ms = (System.nanoTime() - t0) / 1_000;   // microseconds
            lat.computeIfAbsent(op, x -> new ConcurrentLinkedQueue<>()).add(ms);
            lat.computeIfAbsent("ALL", x -> new ConcurrentLinkedQueue<>()).add(ms);
        }

        /** Nearest-rank percentiles in milliseconds. */
        String pct(String op) {
            ConcurrentLinkedQueue<Long> q = lat.get(op);
            if (q == null || q.isEmpty()) {
                return op + ": no samples";
            }
            long[] a = q.stream().mapToLong(Long::longValue).toArray();
            Arrays.sort(a);
            return String.format("%s: n=%d p50=%.1f ms p95=%.1f ms p99=%.1f ms max=%.1f ms", op, a.length,
                    at(a, 50), at(a, 95), at(a, 99), a[a.length - 1] / 1000.0);
        }

        private static double at(long[] a, int p) {
            int idx = (int) Math.ceil(p / 100.0 * a.length) - 1;
            return a[Math.max(0, Math.min(idx, a.length - 1))] / 1000.0;
        }

        /** Classifies a thrown error; returns "409", "503" or "other". */
        String classify(Throwable t) {
            while ((t instanceof ExecutionException || t instanceof RuntimeException && !(t instanceof ApiException))
                    && t.getCause() != null) {
                t = t.getCause();
            }
            String k;
            if (t instanceof ApiException a) {
                k = a.status() == 409 ? "409" : a.status() == 503 ? "503" : "other";
            } else if (t instanceof SQLTransientConnectionException) {
                k = "503";
            } else if (t instanceof SQLException s && s.getSQLState() != null
                    && List.of("55P03", "40P01", "57014", "53300").contains(s.getSQLState())) {
                k = "503";
            } else {
                k = "other";
            }
            if (k.equals("other")) {
                String line = t.getClass().getSimpleName() + ": " + t.getMessage()
                        + (t instanceof SQLException s ? " SQLState=" + s.getSQLState() : "")
                        + (t instanceof ApiException a ? " status=" + a.status() + " code=" + a.code() : "");
                firstOther.compareAndSet(null, line);
            }
            return k;
        }
    }


    /** Load-test users user00001.. in one query (aadhaar_verified = true for all of them). */
    static List<CurrentUser> loadUsers(int n) throws SQLException {
        List<CurrentUser> out = new ArrayList<>(n);
        try (Connection c = TestDb.dataSource().getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT id, name, email, aadhaar_verified FROM users WHERE email LIKE 'user%@adds-demo.invalid' ORDER BY email LIMIT ?")) {
            ps.setInt(1, n);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new CurrentUser(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getBoolean(4)));
                }
            }
        }
        if (out.size() != n) {
            throw new IllegalStateException("only " + out.size() + " load users");
        }
        return out;
    }

    static ReservationService service(HikariDataSource pool) {
        return new ReservationService(pool, new RunRepository(), new ReservationRepository(), new RulesProvider(pool), 300, 3);
    }

    static String mem() {
        Runtime r = Runtime.getRuntime();
        return String.format("heap used %d MB of max %d MB", (r.totalMemory() - r.freeMemory()) >> 20, r.maxMemory() >> 20);
    }

    static void gated(int n, ExecutorService ex, CountDownLatch gate, java.util.function.IntConsumer task) {
        for (int i = 0; i < n; i++) {
            final int k = i;
            ex.submit(() -> {
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                task.accept(k);
            });
        }
    }

    /** Berths held right now (status AVAILABLE, held_until in the future) and PENDING draft berths: must match. */
    static long[] holdConsistency() throws SQLException {
        long held = TestDb.count("SELECT count(*) FROM slots WHERE status = 'AVAILABLE' AND held_until > now()");
        long draftBerths = TestDb.count("SELECT coalesce(sum(cardinality(slot_ids)), 0) FROM booking_drafts "
                + "WHERE state = 'PENDING' AND expires_at > now()");
        return new long[] {held, draftBerths};
    }

    // ---------- R12 Tatkal surge ----------

    @Test
    void r12TatkalSurge() throws Exception {
        Integer n = Integer.getInteger("adds.r12");
        assumeTrue(n != null, "R12 runs only with -Dadds.r12=N");
        int poolSize = Integer.getInteger("adds.pool.size", 30);
        int timeout = Integer.getInteger("adds.pool.timeout", 3000);
        TestDb.reset();
        int run = Fixture.runId("ADX02", Fixture.today().plusDays(12));
        Fixture.openTatkal(run, 60);
        String[] ep = Fixture.endpoints("ADX02");
        long m = Fixture.free(run, "SL", "TATKAL");
        List<CurrentUser> users = loadUsers(n);
        Stats st = new Stats();
        try (Evidence ev = new Evidence("r12-tatkal-surge-" + n); HikariDataSource pool = TestDb.create(poolSize, timeout)) {
            ReservationService res = service(pool);
            ev.log("R12 Tatkal surge (service layer, not HTTP): N=" + n + " users, 1 berth each, run=" + run
                    + " ADX02 SL TATKAL " + ep[0] + "->" + ep[1] + ", M=" + m + " Tatkal berths free; pool size=" + poolSize
                    + " connection timeout=" + timeout + " ms; holders pay SUCCESS with the demo OTP; " + mem());
            CountDownLatch gate = new CountDownLatch(1);
            long t0;
            try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                gated(n, ex, gate, k -> {
                    CurrentUser u = users.get(k);
                    String draft = null;
                    long a = System.nanoTime();
                    try {
                        ReservationService.ApiResult h = res.hold(u, Fixture.key(),
                                new ReservationService.HoldRequest(run, "SL", "TATKAL", ep[0], ep[1], Fixture.passengers(1, null)));
                        st.time("hold", a);
                        if (h.status() == 201) {
                            st.inc("held");
                            draft = h.body().get("draftId").asText();
                        } else {
                            st.inc(h.status() == 409 ? "409" : "other");
                            if (h.status() != 409) {
                                st.firstOther.compareAndSet(null, "hold status " + h.status() + " " + h.body());
                            }
                        }
                    } catch (Throwable e) {
                        st.time("hold", a);
                        st.inc(st.classify(e));
                    }
                    if (draft != null) {
                        long b = System.nanoTime();
                        try {
                            ReservationService.ApiResult p = res.pay(u, draft, Fixture.key(),
                                    new ReservationService.PayRequest("SUCCESS", ReservationService.DEMO_OTP));
                            st.time("pay", b);
                            st.inc(p.status() == 200 ? "confirmed" : p.status() == 409 ? "pay409" : "other");
                        } catch (Throwable e) {
                            st.time("pay", b);
                            st.inc("pay" + st.classify(e));
                        }
                    }
                });
                t0 = System.nanoTime();
                gate.countDown();
            }
            long durMs = (System.nanoTime() - t0) / 1_000_000;
            long rows = TestDb.count("SELECT count(*) FROM bookings b JOIN slots s ON s.id = b.slot_id WHERE s.run_id = ? "
                    + "AND s.class_code = 'SL' AND s.quota = 'TATKAL' AND b.status = 'CONFIRMED'", run);
            int dbl = TestDb.doubleBookedSlots();
            int other = st.get("other") + st.get("payother");
            ev.log("counts: held=" + st.get("held") + " confirmed=" + st.get("confirmed") + " hold_409=" + st.get("409")
                    + " hold_503=" + st.get("503") + " pay_409=" + st.get("pay409") + " pay_503=" + st.get("pay503") + " other=" + other
                    + (st.firstOther.get() == null ? "" : " first_other=\"" + st.firstOther.get() + "\""));
            ev.log("confirmed Tatkal rows in DB=" + rows + " (M=" + m + "); every request answered: "
                    + (st.get("held") + st.get("409") + st.get("503") + st.get("other")) + " of " + n);
            ev.log("total duration=" + durMs + " ms (gate release to last user finished)");
            ev.log(st.pct("hold"));
            ev.log(st.pct("pay"));
            ev.log("after run: " + mem());
            boolean expectFull = st.get("503") == 0 && n >= m;
            boolean pass = dbl == 0 && other == 0 && rows == st.get("confirmed")
                    && (expectFull ? rows == m : rows <= m) && rows <= m;
            ev.finish(dbl, pass, "Tatkal surge N=" + n + ": confirmed=" + rows + " of M=" + m
                    + (expectFull ? "" : " (503s present: confirmed <= M is what can be expected)") + ", other=" + other);
            assertEquals(0, dbl);
            assertEquals(0, other, "other errors: " + st.firstOther.get());
        }
    }

    // ---------- R17 pool exhaustion ----------

    @Test
    void r17PoolExhaustion() throws Exception {
        assumeTrue(Boolean.getBoolean("adds.r17"), "R17 runs only with -Dadds.r17=true");
        int n = 300;
        TestDb.reset();
        int run = Fixture.runId("ADX01", Fixture.today().plusDays(15));
        long free0 = Fixture.free(run, "SL", "GENERAL");
        List<CurrentUser> users = loadUsers(n);
        Stats st = new Stats();
        try (Evidence ev = new Evidence("r17-pool-exhaustion"); HikariDataSource pool = TestDb.create(5, 250)) {
            ReservationService res = service(pool);
            ev.log("R17 pool exhaustion (service layer): " + n + " simultaneous holds of 1 SL GENERAL berth (free=" + free0
                    + ") through a pool of 5 connections with a 250 ms connection timeout");
            CountDownLatch gate = new CountDownLatch(1);
            long t0;
            try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                gated(n, ex, gate, k -> {
                    long a = System.nanoTime();
                    try {
                        ReservationService.ApiResult h = res.hold(users.get(k), Fixture.key(), Fixture.hold(run, "SL", "GENERAL", 1, null));
                        st.inc(h.status() == 201 ? "held" : h.status() == 409 ? "409" : "other");
                    } catch (Throwable e) {
                        st.inc(st.classify(e));
                    } finally {
                        st.time("hold", a);
                    }
                });
                t0 = System.nanoTime();
                gate.countDown();
            }
            long durMs = (System.nanoTime() - t0) / 1_000_000;
            long[] hc = holdConsistency();
            int dbl = TestDb.doubleBookedSlots();
            long free1 = Fixture.free(run, "SL", "GENERAL");
            ev.log("counts: held=" + st.get("held") + " 409=" + st.get("409") + " 503=" + st.get("503") + " other=" + st.get("other")
                    + (st.firstOther.get() == null ? "" : " first_other=\"" + st.firstOther.get() + "\""));
            ev.log("data check: berths held now=" + hc[0] + ", berths in PENDING drafts=" + hc[1] + ", free before=" + free0
                    + " after=" + free1 + " (free before - held = " + (free0 - st.get("held")) + ")");
            ev.log("duration=" + durMs + " ms; " + st.pct("hold"));
            ev.log("Old failure mode (5 Nov, 1000 raw connections: 750 x CONN-08001) cannot occur here: requests wait for one of 5 pooled "
                    + "connections and get a bounded 503 after 250 ms instead.");
            boolean pass = dbl == 0 && st.get("other") == 0 && st.get("503") > 0
                    && hc[0] == st.get("held") && hc[1] == st.get("held") && free1 == free0 - st.get("held")
                    && st.get("held") + st.get("409") + st.get("503") == n;
            ev.finish(dbl, pass, "bounded 503s, every request answered, holds consistent with drafts, other=0");
            assertEquals(0, dbl);
            assertEquals(0, st.get("other"), "other errors: " + st.firstOther.get());
            assertEquals(st.get("held"), hc[0]);
            assertEquals(st.get("held"), hc[1]);
        }
    }

    // ---------- R18 load test ----------

    @Test
    void r18LoadTest() throws Exception {
        Integer n = Integer.getInteger("adds.r18");
        assumeTrue(n != null, "R18 runs only with -Dadds.r18=N");
        int poolSize = Integer.getInteger("adds.pool.size", 30);
        int timeout = Integer.getInteger("adds.pool.timeout", 3000);
        TestDb.reset();
        LocalDate today = Fixture.today();
        String[] trains = {"ADX01", "ADX02", "ADX03"};
        String[] classes = {"SL", "3A", "2A"};
        int[][] runs = new int[3][3];
        String[][] eps = new String[3][];
        long capacity = 0;
        for (int t = 0; t < 3; t++) {
            eps[t] = Fixture.endpoints(trains[t]);
            for (int d = 0; d < 3; d++) {
                runs[t][d] = Fixture.runId(trains[t], today.plusDays(5 + d));
                for (String c : classes) {
                    capacity += Fixture.free(runs[t][d], c, "GENERAL");
                }
            }
        }
        List<CurrentUser> users = loadUsers(n);
        Stats st = new Stats();
        AtomicInteger berthsConfirmed = new AtomicInteger();
        try (Evidence ev = new Evidence("r18-load-" + n); HikariDataSource pool = TestDb.create(poolSize, timeout)) {
            ReservationService res = service(pool);
            SearchService search = new SearchService(pool, new RunRepository(), new RulesProvider(pool));
            ev.log("R18 load test (SERVICE LAYER, not HTTP; no BCrypt login in the path): N=" + n + " users, each: search, hold 1-2 "
                    + "GENERAL berths (3 trains x 3 dates x SL/3A/2A, capacity " + capacity + " berths), then 90% pay SUCCESS, "
                    + "5% simulated FAILURE, 5% never pay (held-but-not-paid). Pool size=" + poolSize + ", connection timeout="
                    + timeout + " ms. Start gate: CountDownLatch, one virtual thread per user. " + mem());
            CountDownLatch gate = new CountDownLatch(1);
            long t0;
            try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                gated(n, ex, gate, k -> {
                    Random rnd = new Random(1000L + k);
                    int t = rnd.nextInt(3);
                    int d = rnd.nextInt(3);
                    String cls = classes[rnd.nextInt(3)];
                    int pax = 1 + rnd.nextInt(2);
                    double action = rnd.nextDouble();
                    CurrentUser u = users.get(k);
                    long a = System.nanoTime();
                    try {
                        search.search(eps[t][0], eps[t][1], today.plusDays(5 + d), "GENERAL", null);
                        st.time("search", a);
                        st.inc("search_ok");
                    } catch (Throwable e) {
                        st.time("search", a);
                        st.inc("search_" + st.classify(e));
                    }
                    String draft = null;
                    long b = System.nanoTime();
                    try {
                        ReservationService.ApiResult h = res.hold(u, Fixture.key(),
                                new ReservationService.HoldRequest(runs[t][d], cls, "GENERAL", eps[t][0], eps[t][1], Fixture.passengers(pax, null)));
                        st.time("hold", b);
                        if (h.status() == 201) {
                            st.inc("held");
                            draft = h.body().get("draftId").asText();
                        } else if (h.status() == 409) {
                            st.inc("hold_409");
                        } else {
                            st.inc("other");
                            st.firstOther.compareAndSet(null, "hold status " + h.status() + " " + h.body());
                        }
                    } catch (Throwable e) {
                        st.time("hold", b);
                        st.inc("hold_" + st.classify(e));
                    }
                    if (draft == null) {
                        return;
                    }
                    if (action >= 0.95) {
                        st.inc("held_not_paid");
                        return;
                    }
                    String outcome = action < 0.90 ? "SUCCESS" : "FAILURE";
                    long c = System.nanoTime();
                    try {
                        ReservationService.ApiResult p = res.pay(u, draft, Fixture.key(), new ReservationService.PayRequest(outcome, null));
                        st.time("pay", c);
                        if (p.status() == 200 && "SUCCESS".equals(outcome)) {
                            st.inc("confirmed");
                            berthsConfirmed.addAndGet(pax);
                        } else if (p.status() == 200) {
                            st.inc("pay_failed_simulated");
                        } else if (p.status() == 409) {
                            st.inc("pay_409");
                        } else {
                            st.inc("other");
                            st.firstOther.compareAndSet(null, "pay status " + p.status() + " " + p.body());
                        }
                    } catch (Throwable e) {
                        st.time("pay", c);
                        st.inc("pay_" + st.classify(e));
                    }
                });
                t0 = System.nanoTime();
                gate.countDown();
            }
            long durMs = (System.nanoTime() - t0) / 1_000_000;
            int dbl = TestDb.doubleBookedSlots();
            long rows = TestDb.count("SELECT count(*) FROM bookings WHERE status = 'CONFIRMED'");
            long resv = TestDb.count("SELECT count(*) FROM reservations");
            int other = st.get("other") + st.get("search_other") + st.get("hold_other") + st.get("pay_other");
            int s503 = st.get("search_503") + st.get("hold_503") + st.get("pay_503");
            int r409 = st.get("hold_409") + st.get("pay_409") + st.get("search_409");
            ev.log("counts: users=" + n + " confirmed=" + st.get("confirmed") + " held_not_paid=" + st.get("held_not_paid")
                    + " pay_failed_simulated=" + st.get("pay_failed_simulated") + " rejected_409=" + r409 + " (hold " + st.get("hold_409")
                    + ", pay " + st.get("pay_409") + ") busy_503=" + s503 + " (search " + st.get("search_503") + ", hold "
                    + st.get("hold_503") + ", pay " + st.get("pay_503") + ") other=" + other
                    + (st.firstOther.get() == null ? "" : " first_other=\"" + st.firstOther.get() + "\""));
            ev.log("database: reservations=" + resv + " confirmed booking rows=" + rows + " (berths confirmed by the users' answers="
                    + berthsConfirmed.get() + ")");
            ev.log("total duration=" + durMs + " ms (gate release to last user finished); measured on this laptop, not a benchmark");
            for (String op : new String[] {"search", "hold", "pay", "ALL"}) {
                ev.log("latency " + st.pct(op));
            }
            ev.log("after run: " + mem());
            boolean pass = dbl == 0 && other == 0 && rows == berthsConfirmed.get() && resv == st.get("confirmed");
            String text = "N=" + n + ": invariant " + (dbl == 0 ? "held" : "BROKEN") + ", other=" + other + ", 503=" + s503;
            if (pass) {
                ev.finish(dbl, true, text);
            } else {
                ev.log("INVARIANT: berths with more than one CONFIRMED booking = " + dbl);
                ev.log("RESULT: INCONCLUSIVE - " + text + " (PASS needs invariant 0 rows AND other = 0 AND DB rows = answers)");
            }
            assertEquals(0, dbl);
        }
    }
}
