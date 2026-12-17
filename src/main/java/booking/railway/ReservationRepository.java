package booking.railway;

import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/**
 * SQL for allocation, drafts, idempotency keys, confirm and reservations. Only bound parameters.
 * The CONSUME statement is the engine's statement (booking.BookingService) verbatim.
 */
@Repository
public class ReservationRepository {

    /** A berth held (or booked) for a passenger. */
    public record Berth(int slotId, String coachNo, int berthNo, String berthType) {
    }

    public record Draft(UUID id, int userId, int runId, String classCode, String quota, int fromStationId,
                        int toStationId, int[] slotIds, String passengersJson, String fareJson,
                        LocalDateTime expiresAt, String state) {
    }

    public record ReservationRow(int id, String pnr, int userId, int runId, String classCode, String quota,
                                 String status, BigDecimal baseFare, BigDecimal tatkalCharge, BigDecimal totalFare,
                                 LocalDateTime createdAt, LocalDateTime cancelledAt,
                                 String trainNo, String trainName, String fromCode, String fromName,
                                 String toCode, String toName, LocalDateTime departureFromOrigin) {
    }

    public record PassengerRow(int bookingId, int slotId, String passengerName, int age, String gender,
                               String berthPreference, String coachNo, int berthNo, String berthType,
                               String status, BigDecimal fareShare, BigDecimal refundAmount,
                               LocalDateTime cancelledAt) {
    }

    // Master Prompt 8.5. The availability condition is inside the same statement as the write; it is
    // repeated in the outer WHERE so a row that changed is never held (then fewer rows come back).
    private static final String ALLOCATE_HEAD =
        "UPDATE slots SET held_by = ?, held_until = now() + make_interval(secs => ?) "
      + "WHERE id IN (SELECT id FROM slots "
      + "  WHERE resource_id = ? AND run_id = ? AND class_code = ? AND quota = ? ";
    private static final String ALLOCATE_TAIL =
        "    AND status = 'AVAILABLE' AND (held_until IS NULL OR held_until < now()) "
      + "  ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED) "
      + "AND status = 'AVAILABLE' AND (held_until IS NULL OR held_until < now()) "
      + "RETURNING id, coach_no, berth_no, berth_type";

    /** Engine CONSUME (booking.BookingService), verbatim. */
    static final String CONSUME =
        "UPDATE slots SET status = 'BOOKED', held_by = NULL, held_until = NULL "
      + "WHERE id = ? AND status = 'AVAILABLE' AND held_by = ? AND held_until > now()";

    /** Holds up to n free berths of one run/class/quota (optionally one berth type). Never waits. */
    public List<Berth> allocate(Connection c, int userId, int holdSeconds, int trainId, int runId, String classCode,
                                String quota, String berthType, int n) throws SQLException {
        if (n <= 0) {
            return List.of();
        }
        String sql = ALLOCATE_HEAD + (berthType == null ? "" : "AND berth_type = ? ") + ALLOCATE_TAIL;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            ps.setInt(i++, userId);
            ps.setInt(i++, holdSeconds);
            ps.setInt(i++, trainId);
            ps.setInt(i++, runId);
            ps.setString(i++, classCode);
            ps.setString(i++, quota);
            if (berthType != null) {
                ps.setString(i++, berthType);
            }
            ps.setInt(i, n);
            List<Berth> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Berth(rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getString(4)));
                }
            }
            return out;
        }
    }

    /**
     * Step 12a: looks up one chosen berth of this train run, class and quota. A plain read, no lock, never
     * decides availability (the engine HOLD does). Empty when the berth is not part of that run/class/quota.
     */
    public Optional<Berth> findBerth(Connection c, int trainId, int runId, String classCode, String quota,
                                     String coachNo, int berthNo) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, coach_no, berth_no, berth_type FROM slots WHERE resource_id = ? AND run_id = ? "
              + "AND class_code = ? AND quota = ? AND coach_no = ? AND berth_no = ?")) {
            ps.setInt(1, trainId);
            ps.setInt(2, runId);
            ps.setString(3, classCode);
            ps.setString(4, quota);
            ps.setString(5, coachNo);
            ps.setInt(6, berthNo);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new Berth(rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getString(4)))
                        : Optional.empty();
            }
        }
    }

    /** Claims an idempotency key. False if the key already exists (waits while another transaction holds it). */
    public boolean claimKey(Connection c, String key, int userId, String endpoint) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO idempotency_keys (key, user_id, endpoint) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")) {
            ps.setString(1, key);
            ps.setInt(2, userId);
            ps.setString(3, endpoint);
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * Stores the response with the key and returns it exactly as stored (jsonb text), so the first answer
     * and every replay are built from the same text.
     */
    public String storeResponse(Connection c, String key, int userId, String endpoint, String json) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE idempotency_keys SET response = ?::jsonb WHERE key = ? AND user_id = ? AND endpoint = ? "
              + "RETURNING response::text")) {
            ps.setString(1, json);
            ps.setString(2, key);
            ps.setInt(3, userId);
            ps.setString(4, endpoint);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    public Optional<String> storedResponse(Connection c, String key, int userId, String endpoint) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT response::text FROM idempotency_keys WHERE key = ? AND user_id = ? AND endpoint = ?")) {
            ps.setString(1, key);
            ps.setInt(2, userId);
            ps.setString(3, endpoint);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        }
    }

    public UUID insertDraft(Connection c, int userId, int runId, String classCode, String quota, int fromId, int toId,
                            int[] slotIds, String passengersJson, String fareJson, int holdSeconds) throws SQLException {
        Integer[] boxed = new Integer[slotIds.length];
        for (int i = 0; i < slotIds.length; i++) {
            boxed[i] = slotIds[i];
        }
        Array arr = c.createArrayOf("integer", boxed);
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO booking_drafts (user_id, run_id, class_code, quota, from_station_id, to_station_id, slot_ids, "
              + "passengers, fare, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, now() + make_interval(secs => ?)) "
              + "RETURNING id")) {
            ps.setInt(1, userId);
            ps.setInt(2, runId);
            ps.setString(3, classCode);
            ps.setString(4, quota);
            ps.setInt(5, fromId);
            ps.setInt(6, toId);
            ps.setArray(7, arr);
            ps.setString(8, passengersJson);
            ps.setString(9, fareJson);
            ps.setInt(10, holdSeconds);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        } finally {
            arr.free();
        }
    }

    /** held_until of the berths just held (same value for all: one statement time). */
    public LocalDateTime heldUntil(Connection c, int slotId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT held_until FROM slots WHERE id = ?")) {
            ps.setInt(1, slotId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getObject(1, LocalDateTime.class);
            }
        }
    }

    public Optional<Draft> findDraft(Connection c, UUID id, int userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, user_id, run_id, class_code, quota, from_station_id, to_station_id, slot_ids, passengers::text, "
              + "fare::text, expires_at, state FROM booking_drafts WHERE id = ? AND user_id = ?")) {
            ps.setObject(1, id);
            ps.setInt(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                Integer[] ids = (Integer[]) rs.getArray(8).getArray();
                int[] slotIds = new int[ids.length];
                for (int i = 0; i < ids.length; i++) {
                    slotIds[i] = ids[i];
                }
                return Optional.of(new Draft(rs.getObject(1, UUID.class), rs.getInt(2), rs.getInt(3), rs.getString(4),
                        rs.getString(5), rs.getInt(6), rs.getInt(7), slotIds, rs.getString(9), rs.getString(10),
                        rs.getObject(11, LocalDateTime.class), rs.getString(12)));
            }
        }
    }

    /** Moves a PENDING draft to a new state. False if it was not PENDING any more. */
    public boolean finishDraft(Connection c, UUID id, String newState) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE booking_drafts SET state = ? WHERE id = ? AND state = 'PENDING'")) {
            ps.setString(1, newState);
            ps.setObject(2, id);
            return ps.executeUpdate() == 1;
        }
    }

    public String draftState(Connection c, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT state FROM booking_drafts WHERE id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** Engine CONSUME for one berth: 1 = consumed, 0 = hold expired or not this user's. */
    public int consume(Connection c, int slotId, int userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(CONSUME)) {
            ps.setInt(1, slotId);
            ps.setInt(2, userId);
            return ps.executeUpdate();
        }
    }

    /** Locks the user row (serialises one user's confirms so the monthly limit cannot be overshot). */
    public void lockUser(Connection c, int userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM users WHERE id = ? FOR UPDATE")) {
            ps.setInt(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
            }
        }
    }

    /** Reservations (tickets/PNRs) the user created in the current calendar month (DB clock). */
    public int ticketsThisMonth(Connection c, int userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT count(*) FROM reservations WHERE user_id = ? AND created_at >= date_trunc('month', localtimestamp)")) {
            ps.setInt(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** Next PNR: 10 digits from pnr_seq (starts at 1000000001). */
    public String nextPnr(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT lpad(nextval('pnr_seq')::text, 10, '0')");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getString(1);
        }
    }

    public int insertReservation(Connection c, String pnr, int userId, int runId, int fromId, int toId, String classCode,
                                 String quota, BigDecimal base, BigDecimal tatkal, BigDecimal total) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO reservations (pnr, user_id, run_id, from_station_id, to_station_id, class_code, quota, "
              + "base_fare, tatkal_charge, total_fare) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id")) {
            ps.setString(1, pnr);
            ps.setInt(2, userId);
            ps.setInt(3, runId);
            ps.setInt(4, fromId);
            ps.setInt(5, toId);
            ps.setString(6, classCode);
            ps.setString(7, quota);
            ps.setBigDecimal(8, base);
            ps.setBigDecimal(9, tatkal);
            ps.setBigDecimal(10, total);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** One bookings row per passenger. The partial unique index is the backstop (23505). */
    public void insertBooking(Connection c, int slotId, int userId, int reservationId, String name, int age,
                              String gender, String berthPreference, BigDecimal fareShare) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO bookings (slot_id, user_id, reservation_id, passenger_name, age, gender, berth_preference, "
              + "fare_share) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setInt(1, slotId);
            ps.setInt(2, userId);
            ps.setInt(3, reservationId);
            ps.setString(4, name);
            ps.setInt(5, age);
            ps.setString(6, gender);
            ps.setString(7, berthPreference);
            ps.setBigDecimal(8, fareShare);
            ps.executeUpdate();
        }
    }

    /**
     * Engine CANCEL pattern for one passenger (booking.BookingService CANCEL_BOOKING plus the reservation and
     * refund columns): only a CONFIRMED row of this user and reservation is changed. 0 rows = nothing to cancel.
     */
    public int cancelBooking(Connection c, int bookingId, int slotId, int userId, int reservationId,
                             BigDecimal refund) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE bookings SET status = 'CANCELLED', cancelled_at = now(), refund_amount = ? "
              + "WHERE id = ? AND slot_id = ? AND user_id = ? AND reservation_id = ? AND status = 'CONFIRMED'")) {
            ps.setBigDecimal(1, refund);
            ps.setInt(2, bookingId);
            ps.setInt(3, slotId);
            ps.setInt(4, userId);
            ps.setInt(5, reservationId);
            return ps.executeUpdate();
        }
    }

    /** Engine FREE_SLOT, verbatim. */
    public void freeSlot(Connection c, int slotId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE slots SET status = 'AVAILABLE' WHERE id = ?")) {
            ps.setInt(1, slotId);
            ps.executeUpdate();
        }
    }

    /** Sets the reservation status from its remaining CONFIRMED passengers; returns the new status. */
    public String refreshReservationStatus(Connection c, int reservationId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE reservations r SET status = CASE WHEN x.left_ = 0 THEN 'CANCELLED' ELSE 'PARTIALLY_CANCELLED' END, "
              + "cancelled_at = CASE WHEN x.left_ = 0 THEN now() ELSE r.cancelled_at END "
              + "FROM (SELECT count(*) FILTER (WHERE status = 'CONFIRMED') AS left_ FROM bookings WHERE reservation_id = ?) x "
              + "WHERE r.id = ? RETURNING r.status")) {
            ps.setInt(1, reservationId);
            ps.setInt(2, reservationId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    private static final String RESERVATION_SELECT =
        "SELECT r.id, r.pnr, r.user_id, r.run_id, r.class_code, r.quota, r.status, r.base_fare, r.tatkal_charge, "
      + "r.total_fare, r.created_at, r.cancelled_at, t.train_no, t.name, fs.code, fs.name, ts.code, ts.name, "
      + "(tr.run_date + o.day_offset) + o.dep_time "
      + "FROM reservations r JOIN train_runs tr ON tr.id = r.run_id JOIN resources t ON t.id = tr.train_id "
      + "JOIN train_stops o ON o.train_id = t.id AND o.stop_seq = 1 "
      + "JOIN stations fs ON fs.id = r.from_station_id JOIN stations ts ON ts.id = r.to_station_id ";

    public Optional<ReservationRow> findReservation(Connection c, String pnr, int userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(RESERVATION_SELECT + "WHERE r.pnr = ? AND r.user_id = ?")) {
            ps.setString(1, pnr);
            ps.setInt(2, userId);
            List<ReservationRow> rows = readReservations(ps);
            return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
        }
    }

    public List<ReservationRow> listReservations(Connection c, int userId, int limit) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(RESERVATION_SELECT + "WHERE r.user_id = ? ORDER BY r.id DESC LIMIT ?")) {
            ps.setInt(1, userId);
            ps.setInt(2, limit);
            return readReservations(ps);
        }
    }

    private static List<ReservationRow> readReservations(PreparedStatement ps) throws SQLException {
        List<ReservationRow> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new ReservationRow(rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getString(5),
                        rs.getString(6), rs.getString(7), rs.getBigDecimal(8), rs.getBigDecimal(9), rs.getBigDecimal(10),
                        rs.getObject(11, LocalDateTime.class), rs.getObject(12, LocalDateTime.class),
                        rs.getString(13), rs.getString(14), rs.getString(15), rs.getString(16), rs.getString(17),
                        rs.getString(18), rs.getObject(19, LocalDateTime.class)));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------------------------- PAYMENTS (simulated)

    /** One stored payment attempt. */
    public record PaymentRow(String txnId, String method, String instrument, BigDecimal amount, String status,
                             String failureCode, LocalDateTime createdAt) {
    }

    /** Header of a draft for the gateway page: train, journey, time left on the DB clock, OTP attempts. */
    public record DraftSummary(String trainNo, String trainName, String fromCode, String fromName, String toCode,
                               String toName, LocalDateTime expiresAt, long secondsLeft, int otpAttempts) {
    }

    /** Writes one payment attempt and returns it as stored (txn id from the sequence, time from the DB clock). */
    public PaymentRow insertPayment(Connection c, UUID draftId, int userId, Integer reservationId, String method,
                                    String instrument, BigDecimal amount, String status, String failureCode)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO payments (txn_id, draft_id, user_id, reservation_id, method, instrument, amount, status, failure_code) "
              + "VALUES ('ADP' || to_char(now(), 'YYMMDD') || lpad(nextval('payment_txn_seq')::text, 8, '0'), ?, ?, ?, ?, ?, ?, ?, ?) "
              + "RETURNING txn_id, method, instrument, amount, status, failure_code, created_at")) {
            ps.setObject(1, draftId);
            ps.setInt(2, userId);
            ps.setObject(3, reservationId, java.sql.Types.INTEGER);
            ps.setString(4, method);
            ps.setString(5, instrument);
            ps.setBigDecimal(6, amount);
            ps.setString(7, status);
            ps.setString(8, failureCode);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return readPayment(rs);
            }
        }
    }

    public int failedPayments(Connection c, UUID draftId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM payments WHERE draft_id = ? AND status = 'FAILED'")) {
            ps.setObject(1, draftId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** Counts one wrong OTP on a PENDING draft. Empty if the draft is not PENDING (or not this user's). */
    public Optional<Integer> addOtpAttempt(Connection c, UUID draftId, int userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE booking_drafts SET otp_attempts = otp_attempts + 1 WHERE id = ? AND user_id = ? AND state = 'PENDING' "
              + "RETURNING otp_attempts")) {
            ps.setObject(1, draftId);
            ps.setInt(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getInt(1)) : Optional.empty();
            }
        }
    }

    public List<PaymentRow> paymentsForDraft(Connection c, UUID draftId) throws SQLException {
        List<PaymentRow> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT txn_id, method, instrument, amount, status, failure_code, created_at FROM payments "
              + "WHERE draft_id = ? ORDER BY id")) {
            ps.setObject(1, draftId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(readPayment(rs));
                }
            }
        }
        return out;
    }

    public Optional<PaymentRow> successfulPayment(Connection c, int reservationId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT txn_id, method, instrument, amount, status, failure_code, created_at FROM payments "
              + "WHERE reservation_id = ? AND status = 'SUCCESS'")) {
            ps.setInt(1, reservationId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(readPayment(rs)) : Optional.empty();
            }
        }
    }

    public int reservationIdByPnr(Connection c, String pnr) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM reservations WHERE pnr = ?")) {
            ps.setString(1, pnr);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    public Optional<DraftSummary> draftSummary(Connection c, UUID draftId, int userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT t.train_no, t.name, fs.code, fs.name, ts.code, ts.name, d.expires_at, "
              + "GREATEST(0, floor(extract(epoch FROM d.expires_at - localtimestamp)))::bigint, d.otp_attempts "
              + "FROM booking_drafts d JOIN train_runs tr ON tr.id = d.run_id JOIN resources t ON t.id = tr.train_id "
              + "JOIN stations fs ON fs.id = d.from_station_id JOIN stations ts ON ts.id = d.to_station_id "
              + "WHERE d.id = ? AND d.user_id = ?")) {
            ps.setObject(1, draftId);
            ps.setInt(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new DraftSummary(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getObject(7, LocalDateTime.class), rs.getLong(8), rs.getInt(9)));
            }
        }
    }

    /** Locks the draft row (decline path) and returns its state. Empty if it does not exist. */
    public Optional<String> lockDraftState(Connection c, UUID draftId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT state FROM booking_drafts WHERE id = ? FOR UPDATE")) {
            ps.setObject(1, draftId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        }
    }

    /** PNR booked by a draft's successful payment, if any (gateway page reloaded after success). */
    public Optional<String> pnrForDraft(Connection c, UUID draftId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT r.pnr FROM payments p JOIN reservations r ON r.id = p.reservation_id "
              + "WHERE p.draft_id = ? AND p.status = 'SUCCESS'")) {
            ps.setObject(1, draftId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        }
    }

    private static PaymentRow readPayment(ResultSet rs) throws SQLException {
        return new PaymentRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBigDecimal(4), rs.getString(5),
                rs.getString(6), rs.getObject(7, LocalDateTime.class));
    }

    public List<PassengerRow> passengers(Connection c, int reservationId) throws SQLException {
        List<PassengerRow> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT b.id, b.slot_id, b.passenger_name, b.age, b.gender, b.berth_preference, s.coach_no, s.berth_no, "
              + "s.berth_type, b.status, b.fare_share, b.refund_amount, b.cancelled_at "
              + "FROM bookings b JOIN slots s ON s.id = b.slot_id WHERE b.reservation_id = ? ORDER BY b.id")) {
            ps.setInt(1, reservationId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new PassengerRow(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getInt(4), rs.getString(5),
                            rs.getString(6), rs.getString(7), rs.getInt(8), rs.getString(9), rs.getString(10),
                            rs.getBigDecimal(11), rs.getBigDecimal(12), rs.getObject(13, LocalDateTime.class)));
                }
            }
        }
        return out;
    }
}
