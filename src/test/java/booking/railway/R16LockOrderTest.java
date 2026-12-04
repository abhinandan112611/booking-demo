package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import booking.BookingService;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * R16: multi-passenger confirm with opposite id orders. Two transactions lock the same two berth rows, one
 * asking (a, b) and the other (b, a), with a barrier after the first lock so both hold one row.
 * Control (unordered, addsdb_test only): a circular wait, PostgreSQL detects it (40P01).
 * Ordered (the engine helper lockSlotsInOrder, as used by confirm and cancel): no deadlock, 10 of 10 finish.
 */
class R16LockOrderTest {

    private static final BookingService ENGINE = new BookingService();

    private static int[] twoSlots() throws SQLException {
        try (Connection c = TestDb.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT id FROM slots WHERE run_id = ? AND class_code = 'SL' ORDER BY id LIMIT 2")) {
            ps.setInt(1, Fixture.runId("ADX06", Fixture.today().plusDays(18)));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                int a = rs.getInt(1);
                rs.next();
                return new int[] {a, rs.getInt(1)};
            }
        }
    }

    private static void lockOne(Connection c, int id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM slots WHERE id = ? FOR UPDATE")) {
            ps.setInt(1, id);
            ps.executeQuery().close();
        }
    }

    /** One transaction: lock first, wait at the barrier, lock second, commit. Returns "OK" or the SQLState. */
    private static String tx(int first, int second, boolean ordered, CyclicBarrier barrier) {
        try (Connection c = TestDb.dataSource().getConnection()) {
            c.setAutoCommit(false);
            try {
                if (ordered) {
                    // The helper sorts: both transactions start with the lower id, so the second one waits there.
                    lockOne(c, Math.min(first, second));
                    barrier.await(5, TimeUnit.SECONDS);
                    ENGINE.lockSlotsInOrder(c, first, second);
                } else {
                    lockOne(c, first);
                    barrier.await(5, TimeUnit.SECONDS);
                    lockOne(c, second);
                }
                c.commit();
                return "OK";
            } catch (SQLException e) {
                c.rollback();
                return e.getSQLState();
            } finally {
                c.setAutoCommit(true);
            }
        } catch (Exception e) {
            return e.getClass().getSimpleName();
        }
    }

    private static String[] pair(int a, int b, boolean ordered) throws Exception {
        // Ordered: the second transaction blocks on the first row, so it cannot reach the barrier; the
        // barrier then only needs the first party.
        CyclicBarrier barrier = new CyclicBarrier(ordered ? 1 : 2);
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> t1 = ex.submit(() -> tx(a, b, ordered, barrier));
            Future<String> t2 = ex.submit(() -> tx(b, a, ordered, barrier));
            return new String[] {t1.get(), t2.get()};
        }
    }

    @Test
    void orderedLockingNeverDeadlocksAndTheControlDoes() throws Exception {
        int[] s = twoSlots();
        try (Evidence ev = new Evidence("r16-lock-order")) {
            ev.log("R16 lock order on berths " + s[0] + " and " + s[1] + " (addsdb_test)");
            String[] control = pair(s[0], s[1], false);
            int deadlocks = (control[0].equals("40P01") ? 1 : 0) + (control[1].equals("40P01") ? 1 : 0);
            ev.log("control (no helper, opposite order): t1=" + control[0] + " t2=" + control[1] + " deadlocks_40P01=" + deadlocks);
            int ok = 0;
            for (int i = 0; i < 10; i++) {
                String[] r = pair(s[0], s[1], true);
                ev.log("ordered run " + (i + 1) + ": t1=" + r[0] + " t2=" + r[1]);
                if (r[0].equals("OK") && r[1].equals("OK")) {
                    ok++;
                }
            }
            ev.log("ordered: " + ok + " of 10 runs finished with both transactions committed");
            ev.finish(TestDb.doubleBookedSlots(), deadlocks == 1 && ok == 10,
                    "control showed one 40P01 (single run: shows it can happen, not how often); ordered locking 10 of 10");
            assertEquals(1, deadlocks, "control should hit one deadlock");
            assertEquals(10, ok);
        }
    }
}
