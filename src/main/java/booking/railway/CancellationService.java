package booking.railway;

import booking.BookingService;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Refund preview and cancellation (Master Prompt 7.4, 8.8). Preview and cancel use the SAME pure
 * RefundCalculator with the DB clock. Cancel is one transaction: slot rows are locked first, in ascending
 * id, through the engine helper; then each passenger's CONFIRMED booking is cancelled (kept as history,
 * never deleted) and its berth freed, so the partial unique index allows it to be booked again.
 */
@Service
public class CancellationService {

    private static final Logger log = LoggerFactory.getLogger(CancellationService.class);

    public record CancelRequest(List<Integer> bookingIds) {
    }

    private record Target(ReservationRepository.PassengerRow p, RefundCalculator.Refund refund) {
    }

    private static final class RetryException extends Exception {
        RetryException() {
            super(null, null, false, false);
        }
    }

    private final DataSource dataSource;
    private final RunRepository runs;
    private final ReservationRepository repo;
    private final RulesProvider rulesProvider;
    private final BookingService engine = new BookingService();
    private final int retryMax;

    @Autowired
    public CancellationService(DataSource dataSource, RunRepository runs, ReservationRepository repo,
                               RulesProvider rulesProvider,
                               @Value("${adds.retry.max:3}") int retryMax) {
        this.dataSource = dataSource;
        this.runs = runs;
        this.repo = repo;
        this.rulesProvider = rulesProvider;
        this.retryMax = retryMax;
    }

    public Map<String, Object> preview(CurrentUser user, String pnr, List<Integer> bookingIds) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            ReservationRepository.ReservationRow r = reservation(c, user, pnr);
            LocalDateTime now = DbClock.now(c);
            List<Target> targets = targets(c, r, bookingIds, now);
            Map<String, Object> out = body(r, targets, now);
            out.put("preview", true);
            return out;
        }
    }

    public Map<String, Object> cancel(CurrentUser user, String pnr, List<Integer> bookingIds) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try (Connection c = dataSource.getConnection()) {
                return cancelOnce(c, user, pnr, bookingIds);
            } catch (RetryException e) {
                log.warn("event=CANCEL_RETRY attempt={} pnr={}", attempt, pnr);
                if (attempt >= retryMax) {
                    throw ApiException.busy();
                }
                try {
                    Thread.sleep(50L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw ApiException.busy();
                }
            }
        }
    }

    private Map<String, Object> cancelOnce(Connection c, CurrentUser user, String pnr, List<Integer> bookingIds)
            throws SQLException, RetryException {
        ReservationRepository.ReservationRow r = reservation(c, user, pnr);
        c.setAutoCommit(false);
        try {
            LocalDateTime now = DbClock.now(c);   // transaction start time = the cancel time
            List<Target> targets = targets(c, r, bookingIds, now);
            int[] slotIds = targets.stream().mapToInt(t -> t.p().slotId()).toArray();
            if (!engine.lockSlotsInOrder(c, slotIds)) {
                throw new SQLException("slot missing", "XX000");
            }
            for (Target t : targets) {
                if (repo.cancelBooking(c, t.p().bookingId(), t.p().slotId(), user.id(), r.id(), t.refund().refund()) == 0) {
                    c.rollback();
                    throw ApiException.conflict("NOTHING_TO_CANCEL", "This passenger is not confirmed any more.");
                }
                repo.freeSlot(c, t.p().slotId());
            }
            String status = repo.refreshReservationStatus(c, r.id());
            c.commit();
            log.info("event=CANCELLED user_id={} pnr={} passengers={} status={}", user.id(), pnr, targets.size(), status);
            Map<String, Object> out = body(r, targets, now);
            out.put("preview", false);
            out.put("reservationStatus", status);
            return out;
        } catch (SQLException e) {
            c.rollback();
            if (ReservationService.isRetryable(e.getSQLState())) {
                throw new RetryException();
            }
            throw e;
        } catch (RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    private ReservationRepository.ReservationRow reservation(Connection c, CurrentUser user, String pnr) throws SQLException {
        if (pnr == null || !pnr.matches("^[0-9]{10}$")) {
            throw ApiException.badRequest("PNR_INVALID", "PNR is 10 digits.");
        }
        return repo.findReservation(c, pnr, user.id()).orElseThrow(() -> ApiException.notFound("PNR"));
    }

    /** CONFIRMED passengers to cancel (all, or the listed booking ids) with their refunds. */
    private List<Target> targets(Connection c, ReservationRepository.ReservationRow r, List<Integer> bookingIds,
                                 LocalDateTime now) throws SQLException {
        RefundCalculator calc = new RefundCalculator(rulesProvider.get());
        Quota quota = Quota.parse(r.quota());
        List<ReservationRepository.PassengerRow> all = repo.passengers(c, r.id());
        Set<Integer> wanted = bookingIds == null || bookingIds.isEmpty() ? null : new HashSet<>(bookingIds);
        if (wanted != null) {
            Set<Integer> known = new HashSet<>();
            all.forEach(p -> known.add(p.bookingId()));
            if (!known.containsAll(wanted)) {
                throw ApiException.notFound("Passenger on this PNR");
            }
        }
        List<Target> out = new ArrayList<>();
        for (ReservationRepository.PassengerRow p : all) {
            if ((wanted == null || wanted.contains(p.bookingId())) && "CONFIRMED".equals(p.status())) {
                out.add(new Target(p, calc.compute(r.classCode(), quota, p.fareShare(), r.departureFromOrigin(), now)));
            }
        }
        if (out.isEmpty()) {
            throw ApiException.conflict("NOTHING_TO_CANCEL", "No confirmed passenger to cancel.");
        }
        return out;
    }

    private static Map<String, Object> body(ReservationRepository.ReservationRow r, List<Target> targets, LocalDateTime now) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pnr", r.pnr());
        out.put("quota", r.quota());
        out.put("classCode", r.classCode());
        out.put("departureFromOrigin", r.departureFromOrigin());
        out.put("cancelTime", now);
        BigDecimal total = BigDecimal.ZERO.setScale(2);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Target t : targets) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("bookingId", t.p().bookingId());
            m.put("name", t.p().passengerName());
            m.put("fare", t.refund().fare());
            m.put("deduction", t.refund().deduction());
            m.put("refund", t.refund().refund());
            m.put("slab", t.refund().slab().name());
            items.add(m);
            total = total.add(t.refund().refund());
        }
        out.put("passengers", items);
        out.put("refundTotal", total);
        out.put("note", "Refund rules are a demo configuration (rules as of 25 Nov 2026, to be verified). No real money moves.");
        return out;
    }
}
