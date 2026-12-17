package booking.railway;

import booking.BookingService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Hold, simulated payment + confirm, history and PNR lookup (Master Prompt 8.3 - 8.7, 8.10).
 *
 * <p>Payment has two request shapes. Legacy: {@code outcome} = SUCCESS, FAILURE or TIMEOUT (used by the tests
 * and scripts; unchanged answers). Gateway: {@code method} = UPI, CARD or NETBANKING with a published test value
 * ({@link PaymentSimulator}); a declined payment keeps the hold so the user can retry with another method,
 * up to {@link #MAX_PAY_ATTEMPTS} attempts. Every attempt that reaches the simulated bank is a row in payments.
 *
 * <p>Concurrency rules kept from the engine: availability is decided only inside conditional UPDATEs
 * (allocation and CONSUME); the confirm transaction locks every held slot row through the ONE engine
 * helper {@link BookingService#lockSlotsInOrder} before anything else is written; the partial unique
 * index is the backstop; the clock is the database clock; transactions are manual
 * (setAutoCommit(false)/commit/rollback), never Spring @Transactional; one pooled connection per call.
 */
@Service
public class ReservationService {

    private static final Logger log = LoggerFactory.getLogger(ReservationService.class);
    private static final Pattern KEY = Pattern.compile("^[A-Za-z0-9-]{8,64}$");
    public static final String DEMO_OTP = "123456";

    /**
     * seats = null: auto-assign (berth preference first, then any berth, SKIP LOCKED). seats given: exactly
     * these berths, seats[i] for passengers[i], held all-or-nothing through the engine HOLD (Step 12a).
     */
    public record HoldRequest(Integer runId, String classCode, String quota, String from, String to,
                              List<BookingValidator.Passenger> passengers, List<BookingValidator.SeatChoice> seats) {

        /** Auto-assign request (no chosen berths). */
        public HoldRequest(Integer runId, String classCode, String quota, String from, String to,
                           List<BookingValidator.Passenger> passengers) {
            this(runId, classCode, quota, from, to, passengers, null);
        }
    }

    /**
     * Legacy shape: outcome (+ otp for Tatkal). Gateway shape: method + upiId / cardNumber / bank + bankAction
     * (+ otp for cards and Tatkal). When method is given, outcome is ignored.
     */
    public record PayRequest(String outcome, String otp, String method, String upiId, String cardNumber, String bank,
                             String bankAction) {

        /** Legacy request (simulated outcome). */
        public PayRequest(String outcome, String otp) {
            this(outcome, otp, null, null, null, null, null);
        }
    }

    /** How the money was (simulated to be) paid, as stored in payments. */
    private record PaymentInfo(String method, String instrument) {
        static final PaymentInfo LEGACY = new PaymentInfo("SIMULATED", "Simulated outcome");
    }

    /** Payment attempts per booking draft before the draft is closed as FAILED (gateway shape). */
    public static final int MAX_PAY_ATTEMPTS = 3;
    /** Wrong OTPs per booking draft before the payment is blocked. */
    public static final int MAX_OTP_ATTEMPTS = 3;

    /** HTTP status + JSON body. Identical for the first answer and every idempotent replay. */
    public record ApiResult(int status, JsonNode body) {
    }

    private static final class RetryException extends Exception {
        private final String sqlState;

        RetryException(String sqlState) {
            super(sqlState, null, false, false);
            this.sqlState = sqlState;
        }
    }

    private final DataSource dataSource;
    private final RunRepository runs;
    private final ReservationRepository repo;
    private final RulesProvider rulesProvider;
    private final BookingService engine = new BookingService();
    // Money stays exact: decimals are read as BigDecimal and keep their scale (620.00, not 620.0 or 6.2E+2).
    private final ObjectMapper json = JsonMapper.builder().findAndAddModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .build();
    private final int holdSeconds;
    private final int retryMax;
    private final long slowBankMs;

    public ReservationService(DataSource dataSource, RunRepository runs, ReservationRepository repo,
                              RulesProvider rulesProvider, int holdSeconds, int retryMax) {
        this(dataSource, runs, repo, rulesProvider, holdSeconds, retryMax, 0);
    }

    @Autowired
    public ReservationService(DataSource dataSource, RunRepository runs, ReservationRepository repo,
                              RulesProvider rulesProvider,
                              @Value("${adds.hold.seconds:300}") int holdSeconds,
                              @Value("${adds.retry.max:3}") int retryMax,
                              @Value("${adds.payment.slow-bank-ms:4000}") long slowBankMs) {
        this.dataSource = dataSource;
        this.runs = runs;
        this.repo = repo;
        this.rulesProvider = rulesProvider;
        this.holdSeconds = holdSeconds;
        this.retryMax = retryMax;
        this.slowBankMs = slowBankMs;
    }

    public int holdSeconds() {
        return holdSeconds;
    }

    // ------------------------------------------------------------------------------------------ HOLD

    public ApiResult hold(CurrentUser user, String idemKey, HoldRequest req) throws SQLException {
        long t0 = System.nanoTime();
        requireKey(idemKey);
        if (req == null || req.runId() == null) {
            throw ApiException.badRequest("RUN_REQUIRED", "runId is required.");
        }
        RuleConfig rules = rulesProvider.get();
        BookingValidator validator = new BookingValidator(rules);
        List<String> errors = new ArrayList<>(validator.validate(req.classCode(), req.quota(), req.passengers()));
        if (req.seats() != null) {
            errors.addAll(validator.validateSeats(req.seats(), req.passengers() == null ? 0 : req.passengers().size()));
        }
        if (!errors.isEmpty()) {
            throw new ApiException(400, "VALIDATION_FAILED", "Please correct the highlighted fields.",
                    Map.of("errors", errors));
        }
        SearchService.requireCode(req.from(), "from");
        SearchService.requireCode(req.to(), "to");
        Quota quota = Quota.parse(req.quota());
        String tatkalError = validator.tatkalEligibilityError(quota, user.aadhaarVerified());
        if (tatkalError != null) {
            throw ApiException.forbidden("TATKAL_REQUIRES_AADHAAR",
                    "Tatkal needs a verified Aadhaar flag (demo). Use the simulated Aadhaar verification first.");
        }
        int n = req.passengers().size();
        log.info("event=VALIDATED user_id={} run_id={} class={} quota={} n={}", user.id(), req.runId(), req.classCode(), quota, n);

        try (Connection c = dataSource.getConnection()) {
            RunRepository.Leg leg = runs.findLeg(c, req.runId(), req.from(), req.to())
                    .orElseThrow(() -> ApiException.notFound("Train run between these stations"));
            boolean hasClass = runs.classes(c, leg.runId()).stream().anyMatch(rc -> rc.classCode().equals(req.classCode()));
            if (!hasClass) {
                throw ApiException.notFound("Class on this train");
            }
            requireWindowOpen(c, rules, leg.runId(), req.classCode(), quota, leg.departureFromOrigin());
            if (!validator.monthlyLimitAllowsAnother(repo.ticketsThisMonth(c, user.id()), user.aadhaarVerified())) {
                throw ApiException.forbidden("MONTHLY_LIMIT", "Monthly ticket limit reached.");
            }
            FareCalculator.Fare per = new FareCalculator(rules).perPassenger(req.classCode(), quota, Math.max(1, leg.distanceKm()));
            List<Berth> chosen = req.seats() == null ? null : resolveSeats(c, leg, req, quota);

            c.setAutoCommit(false);
            try {
                if (!repo.claimKey(c, idemKey, user.id(), "hold")) {
                    c.rollback();
                    return replay(c, idemKey, user.id(), "hold");
                }
                Savepoint sp = c.setSavepoint("alloc");
                Berth[] assigned;
                Berth taken = null;
                if (chosen == null) {
                    assigned = allocate(c, user.id(), leg, req, quota, n);
                } else {
                    taken = holdChosen(c, user.id(), chosen);
                    assigned = taken == null ? chosen.toArray(new Berth[0]) : null;
                }
                ApiResult result;
                if (taken != null) {
                    c.rollback(sp);   // all-or-nothing: no partial hold of the other chosen berths stays
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("status", 409);
                    e.put("error", "SEAT_TAKEN");
                    e.put("message", "Berth " + taken.coachNo() + "-" + taken.berthNo()
                            + " was just taken by someone else. Nothing was held. Please pick again from the refreshed map.");
                    e.put("taken", List.of(Map.of("coach", taken.coachNo(), "berth", taken.berthNo())));
                    result = new ApiResult(409, json.valueToTree(e));
                    log.info("event=SEAT_TAKEN user_id={} run_id={} class={} quota={} n={} berth={}-{} elapsed_ms={}",
                            user.id(), leg.runId(), req.classCode(), quota, n, taken.coachNo(), taken.berthNo(), ms(t0));
                } else if (assigned == null) {
                    c.rollback(sp);   // nothing stays held
                    result = error(409, "UNAVAILABLE", "Not enough berths free right now. Availability changes; you may try again.");
                    log.info("event=HOLD_REFUSED user_id={} run_id={} class={} quota={} n={} elapsed_ms={}",
                            user.id(), leg.runId(), req.classCode(), quota, n, ms(t0));
                } else {
                    int[] slotIds = new int[n];
                    for (int i = 0; i < n; i++) {
                        slotIds[i] = assigned[i].slotId();
                    }
                    Map<String, Object> fare = fareMap(per, n);
                    UUID draftId = repo.insertDraft(c, user.id(), leg.runId(), req.classCode(), quota.name(),
                            leg.fromStationId(), leg.toStationId(), slotIds, write(req.passengers()), write(fare), holdSeconds);
                    LocalDateTime heldUntil = repo.heldUntil(c, slotIds[0]);
                    Map<String, Object> b = new LinkedHashMap<>();
                    b.put("draftId", draftId.toString());
                    b.put("state", "PENDING");
                    b.put("heldUntil", heldUntil);
                    b.put("holdSeconds", holdSeconds);
                    b.put("runId", leg.runId());
                    b.put("trainNo", leg.trainNo());
                    b.put("trainName", leg.trainName());
                    b.put("classCode", req.classCode());
                    b.put("quota", quota.name());
                    b.put("from", leg.fromCode());
                    b.put("to", leg.toCode());
                    b.put("departure", leg.departure());
                    b.put("arrival", leg.arrival());
                    List<Map<String, Object>> berths = new ArrayList<>();
                    for (int i = 0; i < n; i++) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("passenger", req.passengers().get(i).name().trim());
                        m.put("coach", assigned[i].coachNo());
                        m.put("berth", assigned[i].berthNo());
                        m.put("berthType", assigned[i].berthType());
                        berths.add(m);
                    }
                    b.put("berths", berths);
                    b.put("fare", fare);
                    b.put("otpRequired", quota == Quota.TATKAL);
                    result = new ApiResult(201, json.valueToTree(b));
                    log.info("event=HOLD_ACQUIRED user_id={} run_id={} class={} quota={} n={} draft={} elapsed_ms={}",
                            user.id(), leg.runId(), req.classCode(), quota, n, draftId, ms(t0));
                }
                result = parseStored(repo.storeResponse(c, idemKey, user.id(), "hold", write(result)));
                c.commit();
                return result;
            } catch (SQLException e) {
                c.rollback();
                if (isRetryable(e.getSQLState())) {
                    log.warn("event=HOLD_BUSY sqlstate={}", e.getSQLState());
                    throw ApiException.busy();
                }
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    private record Berth(int slotId, String coachNo, int berthNo, String berthType) {
    }

    /**
     * Master Prompt 8.5 inside the caller's transaction: each passenger's preferred berth type first
     * (one berth each), then the rest from any berth type, every statement FOR UPDATE SKIP LOCKED.
     * Returns null when fewer than n berths could be held (the caller rolls back).
     */
    private Berth[] allocate(Connection c, int userId, RunRepository.Leg leg, HoldRequest req, Quota quota, int n)
            throws SQLException {
        Berth[] assigned = new Berth[n];
        int got = 0;
        for (int i = 0; i < n; i++) {
            String pref = req.passengers().get(i).berthPreference();
            if (pref != null && !pref.isEmpty() && !"NONE".equals(pref)) {
                List<ReservationRepository.Berth> b = repo.allocate(c, userId, holdSeconds, leg.trainId(), leg.runId(),
                        req.classCode(), quota.name(), pref, 1);
                if (!b.isEmpty()) {
                    assigned[i] = toBerth(b.get(0));
                    got++;
                }
            }
        }
        if (got < n) {
            List<ReservationRepository.Berth> rest = repo.allocate(c, userId, holdSeconds, leg.trainId(), leg.runId(),
                    req.classCode(), quota.name(), null, n - got);
            if (rest.size() < n - got) {
                return null;
            }
            int k = 0;
            for (int i = 0; i < n; i++) {
                if (assigned[i] == null) {
                    assigned[i] = toBerth(rest.get(k++));
                }
            }
        }
        return assigned;
    }

    /**
     * Step 12a, server-side check: every chosen berth must be a berth of this train run, class and quota.
     * Plain reads before the transaction; anything else is 400. Free or not is NOT decided here.
     */
    private List<Berth> resolveSeats(Connection c, RunRepository.Leg leg, HoldRequest req, Quota quota) throws SQLException {
        List<Berth> out = new ArrayList<>();
        List<String> bad = new ArrayList<>();
        for (BookingValidator.SeatChoice s : req.seats()) {
            Optional<ReservationRepository.Berth> b = repo.findBerth(c, leg.trainId(), leg.runId(), req.classCode(),
                    quota.name(), s.coach(), s.berth());
            if (b.isPresent()) {
                out.add(toBerth(b.get()));
            } else {
                bad.add(s.coach() + "-" + s.berth());
            }
        }
        if (!bad.isEmpty()) {
            throw new ApiException(400, "SEAT_INVALID", "Berth " + String.join(", ", bad) + " is not a " + req.classCode()
                    + " " + quota.name() + " berth on this train run.", Map.of("invalid", bad));
        }
        return out;
    }

    /**
     * Holds the chosen berths inside the caller's transaction with the engine HOLD (one conditional UPDATE
     * per berth, unchanged), in ascending slot id so two requests never wait on each other in a cycle.
     * Returns null when all were held, otherwise the first berth that was not free (the caller rolls back
     * to its savepoint, so no partial hold remains).
     */
    private Berth holdChosen(Connection c, int userId, List<Berth> chosen) throws SQLException {
        List<Berth> ordered = new ArrayList<>(chosen);
        ordered.sort((a, b) -> Integer.compare(a.slotId(), b.slotId()));
        for (Berth b : ordered) {
            if (engine.requestHold(c, b.slotId(), userId, holdSeconds) != booking.Outcome.HELD) {
                return b;
            }
        }
        return null;
    }

    private static Berth toBerth(ReservationRepository.Berth b) {
        return new Berth(b.slotId(), b.coachNo(), b.berthNo(), b.berthType());
    }

    // ------------------------------------------------------------------------------------------ PAY

    public ApiResult pay(CurrentUser user, String draftIdText, String idemKey, PayRequest req) throws SQLException {
        requireKey(idemKey);
        UUID draftId = parseUuid(draftIdText);
        if (req != null && req.method() != null && !req.method().isBlank()) {
            return payThroughGateway(user, draftId, idemKey, req);
        }
        String outcome = req == null || req.outcome() == null ? "" : req.outcome();
        if (!outcome.equals("SUCCESS") && !outcome.equals("FAILURE") && !outcome.equals("TIMEOUT")) {
            throw ApiException.badRequest("OUTCOME_INVALID", "outcome must be SUCCESS, FAILURE or TIMEOUT (simulated).");
        }
        String endpoint = "pay:" + draftId;
        try (Connection c = dataSource.getConnection()) {
            ReservationRepository.Draft draft = repo.findDraft(c, draftId, user.id())
                    .orElseThrow(() -> ApiException.notFound("Booking draft"));
            if (!outcome.equals("SUCCESS")) {
                boolean timeout = outcome.equals("TIMEOUT");
                return closeWithFailure(c, user, draft, idemKey, endpoint, PaymentInfo.LEGACY,
                        timeout ? "BANK_TIMEOUT" : "BANK_DECLINED", timeout, true);
            }
            if (Quota.TATKAL.name().equals(draft.quota()) && otpLimitReached(c, user, draft, req.otp())) {
                return closeWithFailure(c, user, draft, idemKey, endpoint, PaymentInfo.LEGACY, "OTP_ATTEMPTS_EXCEEDED",
                        false, false);
            }
        }
        return confirmWithRetry(user, draftId, idemKey, endpoint, PaymentInfo.LEGACY);
    }

    /** Gateway shape: the simulated bank decides from the test value (or the mock bank page button). */
    private ApiResult payThroughGateway(CurrentUser user, UUID draftId, String idemKey, PayRequest req) throws SQLException {
        PaymentSimulator.Decision d = PaymentSimulator.decide(req.method(), req.upiId(), req.cardNumber(), req.bank(),
                req.bankAction());
        PaymentInfo info = new PaymentInfo(d.method().name(), d.instrument());
        String endpoint = "pay:" + draftId;
        try (Connection c = dataSource.getConnection()) {
            ReservationRepository.Draft draft = repo.findDraft(c, draftId, user.id())
                    .orElseThrow(() -> ApiException.notFound("Booking draft"));
            boolean otpNeeded = d.otpRequired() || Quota.TATKAL.name().equals(draft.quota());
            if (otpNeeded && otpLimitReached(c, user, draft, req.otp())) {
                return closeWithFailure(c, user, draft, idemKey, endpoint, info, "OTP_ATTEMPTS_EXCEEDED", false, false);
            }
        }
        if (d.slow() && slowBankMs > 0) {
            try {
                Thread.sleep(slowBankMs);          // the bank "thinks"; no connection or lock is held meanwhile
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ApiException.busy();
            }
        }
        if (d.result() == PaymentSimulator.Result.SUCCESS) {
            return confirmWithRetry(user, draftId, idemKey, endpoint, info);
        }
        try (Connection c = dataSource.getConnection()) {
            ReservationRepository.Draft draft = repo.findDraft(c, draftId, user.id())
                    .orElseThrow(() -> ApiException.notFound("Booking draft"));
            return closeWithFailure(c, user, draft, idemKey, endpoint, info, d.failureCode(),
                    d.result() == PaymentSimulator.Result.TIMEOUT, false);
        }
    }

    /**
     * OTP check. Correct OTP: false. Wrong OTP: counts it on the draft and throws 403 OTP_INVALID while attempts
     * remain; returns true when this was the last allowed attempt (the caller then blocks the payment).
     * An empty OTP is not counted.
     */
    private boolean otpLimitReached(Connection c, CurrentUser user, ReservationRepository.Draft draft, String otp)
            throws SQLException {
        if (DEMO_OTP.equals(otp)) {
            return false;
        }
        if (otp == null || otp.isBlank()) {
            throw ApiException.forbidden("OTP_INVALID", "Enter the OTP. This demo uses the fixed OTP shown on screen.");
        }
        Optional<Integer> used = repo.addOtpAttempt(c, draft.id(), user.id());
        if (used.isEmpty()) {
            throw ApiException.conflict("ALREADY_PROCESSED", "This booking draft is already " + repo.draftState(c, draft.id()) + ".");
        }
        int left = MAX_OTP_ATTEMPTS - used.get();
        if (left <= 0) {
            log.info("event=OTP_LIMIT user_id={} draft={}", user.id(), draft.id());
            return true;
        }
        throw new ApiException(403, "OTP_INVALID", "Wrong OTP. This demo uses the fixed OTP shown on screen. "
                + left + " attempt(s) left.", Map.of("otpAttemptsLeft", left));
    }

    private ApiResult confirmWithRetry(CurrentUser user, UUID draftId, String idemKey, String endpoint, PaymentInfo info)
            throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try (Connection c = dataSource.getConnection()) {
                return confirm(c, user, draftId, idemKey, endpoint, info);
            } catch (RetryException e) {
                log.warn("event=CONFIRM_RETRY attempt={} sqlstate={} draft={}", attempt, e.sqlState, draftId);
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

    /**
     * A payment that did not go through: one transaction that claims the key, records the attempt in payments
     * and stores the answer. Legacy FAILURE/TIMEOUT, a gateway timeout, an OTP block or the last allowed attempt
     * close the draft (FAILED or EXPIRED; the held berths free themselves when the hold expires). Any other
     * gateway decline keeps the draft PENDING so the user can retry with another method while the hold lasts.
     */
    private ApiResult closeWithFailure(Connection c, CurrentUser user, ReservationRepository.Draft draft, String idemKey,
                                       String endpoint, PaymentInfo info, String failureCode, boolean timeout,
                                       boolean legacy) throws SQLException {
        c.setAutoCommit(false);
        try {
            if (!repo.claimKey(c, idemKey, user.id(), endpoint)) {
                c.rollback();
                return replay(c, idemKey, user.id(), endpoint);
            }
            String state = repo.lockDraftState(c, draft.id()).orElseThrow();
            ApiResult result;
            if (!"PENDING".equals(state)) {
                result = error(409, "ALREADY_PROCESSED", "This booking draft is already " + state + ".");
            } else {
                int failedBefore = repo.failedPayments(c, draft.id());
                boolean closes = legacy || timeout || "OTP_ATTEMPTS_EXCEEDED".equals(failureCode)
                        || failedBefore + 1 >= MAX_PAY_ATTEMPTS;
                String newState = timeout ? "EXPIRED" : "FAILED";
                if (closes) {
                    repo.finishDraft(c, draft.id(), newState);
                }
                ReservationRepository.PaymentRow p = repo.insertPayment(c, draft.id(), user.id(), null, info.method(),
                        info.instrument(), draftTotal(draft), timeout ? "TIMEOUT" : "FAILED", failureCode);
                log.info("event=PAYMENT_{} user_id={} draft={} code={} closes={}", p.status(), user.id(), draft.id(),
                        failureCode, closes);
                Map<String, Object> b = new LinkedHashMap<>();
                if (legacy) {
                    b.put("draftId", draft.id().toString());
                    b.put("state", newState);
                    b.put("message", "Simulated payment " + (timeout ? "timeout" : "failure")
                            + ". No booking was made. The held berths become free when the hold expires.");
                    b.put("payment", paymentMap(p));
                    result = new ApiResult(200, json.valueToTree(b));
                } else {
                    String why = !timeout && !"OTP_ATTEMPTS_EXCEEDED".equals(failureCode) && closes
                            ? PaymentSimulator.message("ATTEMPTS_EXCEEDED") : PaymentSimulator.message(failureCode);
                    b.put("status", 402);
                    b.put("error", failureCode);
                    b.put("message", closes ? why + " No booking was made; the held berths are released when the hold ends."
                            : PaymentSimulator.message(failureCode) + " You can try another payment method.");
                    b.put("draftId", draft.id().toString());
                    b.put("state", closes ? newState : "PENDING");
                    b.put("retryable", !closes);
                    b.put("attemptsLeft", closes ? 0 : MAX_PAY_ATTEMPTS - failedBefore - 1);
                    b.put("payment", paymentMap(p));
                    result = new ApiResult(402, json.valueToTree(b));
                }
            }
            result = parseStored(repo.storeResponse(c, idemKey, user.id(), endpoint, write(result)));
            c.commit();
            return result;
        } catch (SQLException e) {
            c.rollback();
            if (isRetryable(e.getSQLState())) {
                throw ApiException.busy();
            }
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    /** ONE transaction (Master Prompt 8.6). Never reports CONFIRMED before commit returns. */
    private ApiResult confirm(Connection c, CurrentUser user, UUID draftId, String idemKey, String endpoint,
                              PaymentInfo info) throws SQLException, RetryException {
        long t0 = System.nanoTime();
        RuleConfig rules = rulesProvider.get();
        c.setAutoCommit(false);
        try {
            if (!repo.claimKey(c, idemKey, user.id(), endpoint)) {
                c.rollback();
                return replay(c, idemKey, user.id(), endpoint);
            }
            log.info("event=TX_STARTED user_id={} draft={}", user.id(), draftId);
            ReservationRepository.Draft d = repo.findDraft(c, draftId, user.id()).orElseThrow();
            Savepoint work = c.setSavepoint("work");
            ApiResult result = recordConfirmPayment(c, user, d, info, confirmWork(c, user, d, rules, work));
            result = parseStored(repo.storeResponse(c, idemKey, user.id(), endpoint, write(result)));
            c.commit();
            log.info("event={} user_id={} draft={} status={} elapsed_ms={}",
                    result.status() == 200 ? "COMMIT" : "COMMIT_REJECTION", user.id(), draftId, result.status(), ms(t0));
            return result;
        } catch (SQLException e) {
            c.rollback();
            log.info("event=ROLLBACK user_id={} draft={} sqlstate={}", user.id(), draftId, e.getSQLState());
            if (isRetryable(e.getSQLState())) {
                throw new RetryException(e.getSQLState());
            }
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    /**
     * The simulated bank said yes. Booked: a SUCCESS payment tied to the reservation. Refused (hold expired,
     * window closed, already paid...): a REVERSED payment, i.e. the simulated debit is given back at once.
     * Same transaction as the confirm, so a rollback leaves no payment row behind.
     */
    private ApiResult recordConfirmPayment(Connection c, CurrentUser user, ReservationRepository.Draft d, PaymentInfo info,
                                           ApiResult result) throws SQLException {
        boolean booked = result.status() == 200;
        Integer resId = booked ? repo.reservationIdByPnr(c, result.body().get("pnr").asText()) : null;
        String code = booked ? null : result.body().path("error").asText(null);
        ReservationRepository.PaymentRow p = repo.insertPayment(c, d.id(), user.id(), resId, info.method(), info.instrument(),
                draftTotal(d), booked ? "SUCCESS" : "REVERSED", code);
        ObjectNode body = result.body().deepCopy();
        Map<String, Object> pm = paymentMap(p);
        if (!booked) {
            pm.put("note", "The bank approved, but the booking was refused, so the simulated debit was reversed.");
        }
        body.set("payment", json.valueToTree(pm));
        return new ApiResult(result.status(), body);
    }

    private Map<String, Object> paymentMap(ReservationRepository.PaymentRow p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("txnId", p.txnId());
        m.put("method", p.method());
        m.put("instrument", p.instrument());
        m.put("amount", p.amount());
        m.put("status", p.status());
        if (p.failureCode() != null) {
            m.put("failureCode", p.failureCode());
        }
        m.put("at", p.createdAt());
        return m;
    }

    private BigDecimal draftTotal(ReservationRepository.Draft d) throws SQLException {
        try {
            return json.readTree(d.fareJson()).get("total").decimalValue();
        } catch (JsonProcessingException e) {
            throw new SQLException("draft JSON unreadable", "XX000", e);
        }
    }

    private ApiResult confirmWork(Connection c, CurrentUser user, ReservationRepository.Draft d, RuleConfig rules,
                                  Savepoint work) throws SQLException {
        Quota quota = Quota.parse(d.quota());
        // 1. Window re-check with the DB clock, inside the transaction, before CONSUME.
        LocalDateTime dep = runs.departureFromOrigin(c, d.runId()).orElseThrow();
        BookingWindow.Result w = new BookingWindow(rules).evaluateWithDemoOverride(DbClock.now(c), d.classCode(), quota,
                dep, runs.tatkalOverrideActive(c, d.runId()));
        if (!w.isOpen()) {
            return error(403, "WINDOW_CLOSED", "Booking is closed for this train and class.");
        }
        // 2. Lock order: every held slot row, ascending, through the ONE engine helper.
        if (!engine.lockSlotsInOrder(c, d.slotIds())) {
            throw new SQLException("held slot missing", "XX000");
        }
        // 3. Per-user serialisation for the monthly limit (slot rows first, then the user row).
        repo.lockUser(c, user.id());
        if (!new BookingValidator(rules).monthlyLimitAllowsAnother(repo.ticketsThisMonth(c, user.id()), user.aadhaarVerified())) {
            return error(403, "MONTHLY_LIMIT", "Monthly ticket limit reached.");
        }
        // 4. Draft must still be PENDING (a second pay with another key ends here).
        if (!repo.finishDraft(c, d.id(), "PAID")) {
            return error(409, "ALREADY_PROCESSED", "This booking draft is already " + repo.draftState(c, d.id()) + ".");
        }
        // 5. CONSUME every hold (engine SQL). 0 rows = expired or not ours.
        for (int slotId : d.slotIds()) {
            if (repo.consume(c, slotId, user.id()) == 0) {
                c.rollback(work);
                repo.finishDraft(c, d.id(), "EXPIRED");
                log.info("event=CONSUME_REFUSED user_id={} draft={} slot={}", user.id(), d.id(), slotId);
                return error(409, "REJECTED_HOLD_EXPIRED", "Your hold expired. Please search again.");
            }
        }
        log.info("event=CONSUME_OK user_id={} draft={} n={}", user.id(), d.id(), d.slotIds().length);
        // 6. Reservation + one bookings row per passenger.
        List<BookingValidator.Passenger> passengers;
        JsonNode fare;
        try {
            passengers = List.of(json.readValue(d.passengersJson(), BookingValidator.Passenger[].class));
            fare = json.readTree(d.fareJson());
        } catch (JsonProcessingException e) {
            throw new SQLException("draft JSON unreadable", "XX000", e);
        }
        int n = d.slotIds().length;
        String pnr = repo.nextPnr(c);
        try {
            int resId = repo.insertReservation(c, pnr, user.id(), d.runId(), d.fromStationId(), d.toStationId(),
                    d.classCode(), d.quota(), fare.get("totalBase").decimalValue(), fare.get("totalTatkalCharge").decimalValue(),
                    fare.get("total").decimalValue());
            for (int i = 0; i < n; i++) {
                BookingValidator.Passenger p = passengers.get(i);
                String pref = p.berthPreference() == null || p.berthPreference().isEmpty() ? "NONE" : p.berthPreference();
                repo.insertBooking(c, d.slotIds()[i], user.id(), resId, p.name().trim(), p.age(), p.gender(), pref,
                        fare.get("perPassenger").get("total").decimalValue());
            }
        } catch (SQLException e) {
            if ("23505".equals(e.getSQLState())) {
                c.rollback(work);
                repo.finishDraft(c, d.id(), "FAILED");
                log.error("event=INDEX_BACKSTOP_FIRED user_id={} draft={} (hold layer let a duplicate through)", user.id(), d.id());
                return error(409, "REJECTED_DUPLICATE", "This berth was already booked.");
            }
            throw e;
        }
        log.info("event=INSERT_OK user_id={} draft={} pnr={}", user.id(), d.id(), pnr);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("state", "PAID");
        b.put("status", "CONFIRMED");
        b.put("pnr", pnr);
        b.put("draftId", d.id().toString());
        b.put("passengers", n);
        b.put("totalFare", fare.get("total"));
        b.put("message", "Simulated payment successful. DEMO - not a valid travel document.");
        return new ApiResult(200, json.valueToTree(b));
    }

    // ------------------------------------------------------------------------------------------ READS

    public List<Map<String, Object>> history(CurrentUser user) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (ReservationRepository.ReservationRow r : repo.listReservations(c, user.id(), 50)) {
                out.add(view(c, r));
            }
            return out;
        }
    }

    /** Booking draft for the payment gateway page: amount, time left, attempts left, attempts so far. */
    public Map<String, Object> draft(CurrentUser user, String draftIdText) throws SQLException {
        UUID id = parseUuid(draftIdText);
        try (Connection c = dataSource.getConnection()) {
            ReservationRepository.Draft d = repo.findDraft(c, id, user.id()).orElseThrow(() -> ApiException.notFound("Booking draft"));
            ReservationRepository.DraftSummary s = repo.draftSummary(c, id, user.id()).orElseThrow();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("draftId", d.id().toString());
            m.put("state", d.state());
            m.put("trainNo", s.trainNo());
            m.put("trainName", s.trainName());
            m.put("from", s.fromCode());
            m.put("fromName", s.fromName());
            m.put("to", s.toCode());
            m.put("toName", s.toName());
            m.put("classCode", d.classCode());
            m.put("quota", d.quota());
            m.put("passengers", d.slotIds().length);
            try {
                m.put("fare", json.readTree(d.fareJson()));
            } catch (JsonProcessingException e) {
                throw new SQLException("draft JSON unreadable", "XX000", e);
            }
            m.put("expiresAt", s.expiresAt());
            m.put("secondsLeft", "PENDING".equals(d.state()) ? s.secondsLeft() : 0);
            m.put("tatkalOtp", Quota.TATKAL.name().equals(d.quota()));
            m.put("otpAttemptsLeft", Math.max(0, MAX_OTP_ATTEMPTS - s.otpAttempts()));
            int failed = repo.failedPayments(c, id);
            m.put("attemptsLeft", "PENDING".equals(d.state()) ? Math.max(0, MAX_PAY_ATTEMPTS - failed) : 0);
            List<Map<String, Object>> ps = new ArrayList<>();
            for (ReservationRepository.PaymentRow p : repo.paymentsForDraft(c, id)) {
                ps.add(paymentMap(p));
            }
            m.put("payments", ps);
            repo.pnrForDraft(c, id).ifPresent(pnr -> m.put("pnr", pnr));
            m.put("testValues", PaymentSimulator.testValues());
            m.put("banks", PaymentSimulator.BANKS);
            m.put("notice", "Simulated payment. No money moves. Never enter real card, UPI or bank details.");
            return m;
        }
    }

    public Map<String, Object> byPnr(CurrentUser user, String pnr) throws SQLException {
        if (pnr == null || !pnr.matches("^[0-9]{10}$")) {
            throw ApiException.badRequest("PNR_INVALID", "PNR is 10 digits.");
        }
        try (Connection c = dataSource.getConnection()) {
            ReservationRepository.ReservationRow r = repo.findReservation(c, pnr, user.id())
                    .orElseThrow(() -> ApiException.notFound("PNR"));
            return view(c, r);
        }
    }

    Map<String, Object> view(Connection c, ReservationRepository.ReservationRow r) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pnr", r.pnr());
        m.put("status", r.status());
        m.put("trainNo", r.trainNo());
        m.put("trainName", r.trainName());
        m.put("from", r.fromCode());
        m.put("fromName", r.fromName());
        m.put("to", r.toCode());
        m.put("toName", r.toName());
        m.put("classCode", r.classCode());
        m.put("quota", r.quota());
        m.put("departureFromOrigin", r.departureFromOrigin());
        m.put("baseFare", r.baseFare());
        m.put("tatkalCharge", r.tatkalCharge());
        m.put("totalFare", r.totalFare());
        m.put("bookedAt", r.createdAt());
        m.put("cancelledAt", r.cancelledAt());
        List<Map<String, Object>> ps = new ArrayList<>();
        for (ReservationRepository.PassengerRow p : repo.passengers(c, r.id())) {
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("bookingId", p.bookingId());
            pm.put("name", p.passengerName());
            pm.put("age", p.age());
            pm.put("gender", p.gender());
            pm.put("coach", p.coachNo());
            pm.put("berth", p.berthNo());
            pm.put("berthType", p.berthType());
            pm.put("status", p.status());
            pm.put("fareShare", p.fareShare());
            pm.put("refundAmount", p.refundAmount());
            ps.add(pm);
        }
        m.put("passengers", ps);
        repo.successfulPayment(c, r.id()).ifPresent(p -> m.put("payment", paymentMap(p)));
        m.put("notice", "DEMO - not a valid travel document");
        return m;
    }

    // ------------------------------------------------------------------------------------------ HELPERS

    private void requireWindowOpen(Connection c, RuleConfig rules, int runId, String cls, Quota quota, LocalDateTime dep)
            throws SQLException {
        BookingWindow.Result w = new BookingWindow(rules).evaluateWithDemoOverride(DbClock.now(c), cls, quota, dep,
                runs.tatkalOverrideActive(c, runId));
        if (!w.isOpen()) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("window", w.state().name());
            d.put("opensAt", w.opensAt());
            d.put("closesAt", w.closesAt());
            String msg = w.state() == BookingWindow.State.NOT_YET_OPEN
                    ? "Booking opens at " + w.opensAt() + " (IST)." : "Booking is closed for this train and class.";
            throw new ApiException(403, "WINDOW_CLOSED", msg, d);
        }
    }

    static Map<String, Object> fareMap(FareCalculator.Fare per, int n) {
        FareCalculator.Fare all = per.times(n);
        Map<String, Object> f = new LinkedHashMap<>();
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("baseFare", per.baseFare());
        p.put("tatkalCharge", per.tatkalCharge());
        p.put("gst", per.gst());
        p.put("total", per.total());
        f.put("perPassenger", p);
        f.put("passengers", n);
        f.put("totalBase", all.baseFare());
        f.put("totalTatkalCharge", all.tatkalCharge());
        f.put("totalGst", all.gst());
        f.put("total", all.total());
        f.put("note", "Demo fare formula, not an official fare.");
        return f;
    }

    private ApiResult replay(Connection c, String key, int userId, String endpoint) throws SQLException {
        Optional<String> stored = repo.storedResponse(c, key, userId, endpoint);
        if (stored.isEmpty()) {
            throw ApiException.busy();
        }
        log.info("event=IDEMPOTENT_REPLAY user_id={} endpoint={}", userId, endpoint);
        return parseStored(stored.get());
    }

    /** Parses a stored {status, body} response; used for the first answer and for every replay alike. */
    private ApiResult parseStored(String stored) throws SQLException {
        try {
            JsonNode n = json.readTree(stored);
            return new ApiResult(n.get("status").asInt(), n.get("body"));
        } catch (JsonProcessingException e) {
            throw new SQLException("stored idempotent response unreadable", "XX000", e);
        }
    }

    private ApiResult error(int status, String code, String message) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("status", status);
        b.put("error", code);
        b.put("message", message);
        return new ApiResult(status, json.valueToTree(b));
    }

    private String write(Object o) {
        try {
            if (o instanceof ApiResult r) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("status", r.status());
                m.put("body", r.body());
                return json.writeValueAsString(m);
            }
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void requireKey(String key) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw ApiException.badRequest("IDEMPOTENCY_KEY_REQUIRED",
                    "Header Idempotency-Key is required (8-64 letters, digits or dashes).");
        }
    }

    private static UUID parseUuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw ApiException.notFound("Booking draft");
        }
    }

    static boolean isRetryable(String sqlState) {
        return "40P01".equals(sqlState) || "55P03".equals(sqlState);
    }

    private static long ms(long t0) {
        return (System.nanoTime() - t0) / 1_000_000;
    }
}
