# ADDS - railway ticket reservation demo

Team 2, KLE Technological University, Foundation Integration Course mini project.

> **ADDS is a student demonstration project. Payments are simulated. No real tickets are issued.**
> ADDS is not affiliated with any railway or ticketing operator. Trains, timetables, fares and berths are
> synthetic. Aadhaar verification and OTP are simulated: no Aadhaar number is ever asked for or stored.

ADDS is a railway reservation website with only two quotas, **GENERAL** and **TATKAL**. It is built on top of an
earlier concurrency engine (Java 21, JDBC, PostgreSQL 17) that showed a double-booking defect under concurrent
load and then fixed it with a hold, a transaction and a partial unique index. ADDS adds a railway domain,
a Spring Boot web layer, a plain HTML/JS frontend and a 10,000-user load test, without changing the engine.

Contents: [Run it](#run-it) - [Demo accounts](#demo-accounts) - [Architecture](#architecture) -
[API](#api) - [Tests](#tests) - [Test-case table](#test-case-table) - [Load test](#load-test-measured-on-this-laptop) -
[Real vs synthetic data](#which-data-is-real-and-which-is-synthetic) - [Disclosures](#disclosures-and-limitations) -
[Viewing the database](#viewing-the-database)

## Run it

Needs JDK 21, Maven 3.9+, PostgreSQL 17, Git. Commands are for Windows PowerShell 5.1.

1. **Databases.** A database administrator creates the role `booking_app` and three databases owned by it:
   `bookingdb` (the original engine evidence), `addsdb` (ADDS app data) and `addsdb_test` (scratch copy for
   destructive tests and load tests).
2. **Credentials** come only from environment variables, never from source code:

        $env:DB_USER = "booking_app"
        $env:DB_PASSWORD = "<your password>"

3. **Schema and data** (run on `addsdb_test` first, then on `addsdb`; every script is additive and idempotent):

        $env:PGPASSWORD = $env:DB_PASSWORD
        psql -w -v ON_ERROR_STOP=1 -U booking_app -h localhost -d addsdb -f sql\adds_schema.sql
        psql -w -v ON_ERROR_STOP=1 -U booking_app -h localhost -d addsdb -f sql\stations_seed.sql
        psql -w -v ON_ERROR_STOP=1 -U booking_app -h localhost -d addsdb -f sql\adds_generate.sql
        psql -w -v ON_ERROR_STOP=1 -U booking_app -h localhost -d addsdb -f sql\adds_gst_base.sql

   `adds_generate.sql` creates a 62-day run window that starts at the current date. The expected counts are
   182 stations, 10 trains, 620 runs, 455,080 berths, 10,005 users and 54 config rules.
4. **Start the app** (port 8080). Point it at the database you want:

        $env:ADDS_DB_URL = "jdbc:postgresql://localhost:5432/addsdb"
        mvn -q spring-boot:run

   For the admin page, add the demo profile and a token of your own choice before `mvn`:

        $env:SPRING_PROFILES_ACTIVE = "demo"
        $env:ADMIN_TOKEN = "<a long random string>"

5. Open http://localhost:8080/ . Check the database and session settings in use at http://localhost:8080/api/health .
   Sign in at http://localhost:8080/login.html and create an account at http://localhost:8080/register.html
   (separate pages since Step 13; after registering, a "Successfully registered" pop-up leads to the login page,
   and registering does not sign you in). My Account (account.html) is the profile and simulated Aadhaar page
   and needs a session; pages that need one send a logged-out visitor to login.html and back afterwards.

`sql\adds_reset_test.sql` clears booking state but refuses to run on any database other than `addsdb_test`.

### Run it on the cloud (Render + Neon)

1. **Database (Neon, free).** Create a project and copy the **direct** connection details (host without
   `-pooler`; a transaction pooler would drop the per-connection time zone and timeouts). From this folder, load
   the schema and data once (same four scripts as step 3):

        $env:PGPASSWORD = "<neon password>"
        psql -w -v ON_ERROR_STOP=1 "host=<neon host> dbname=<neon db> user=<neon user> sslmode=require" -f sql\adds_schema.sql
        (then sql\stations_seed.sql, sql\adds_generate.sql, sql\adds_gst_base.sql)

2. **App (Render, free).** New Web Service from this GitHub repo, runtime **Docker** (the `Dockerfile` builds the
   jar and runs it on the port Render gives in `PORT`). Health check path: `/api/health`. Environment variables:

        ADDS_DB_URL = jdbc:postgresql://<neon host>/<neon db>?sslmode=require
        DB_USER     = <neon user>
        DB_PASSWORD = <neon password>
        SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE = 10

   Double booking is still prevented on the cloud: every app instance uses the same database, and the hold,
   CONSUME and the partial unique index all run there. A free Render service sleeps when idle, so the first
   page after a pause can take a minute. `adds_generate.sql` creates runs for 62 days from the day it is run.

## Demo accounts

| Account | Password | Notes |
|---|---|---|
| demo1@adds-demo.invalid ... demo5@adds-demo.invalid | `adds-demo-2026` (shared, public demo password) | Start with Aadhaar not verified, so the simulated verify screen can be shown. Only the BCrypt hash is stored. |
| user00001@adds-demo.invalid ... user10000@adds-demo.invalid | none (cannot log in) | Load-test users. `password_hash` is NULL, so login answers 401 exactly like a wrong password. Seeded as Aadhaar-verified (simulated) so Tatkal can be load-tested. |

Tatkal opens one day before the journey (AC classes at 10:00, non-AC at 11:00). For a demo outside those hours,
the admin page can keep Tatkal open for one run for 1 to 120 minutes (demo profile only).

## Architecture

```
Browser (static HTML/CSS/vanilla JS, src/main/resources/static)
   |  JSON over HTTP, session cookie ADDS_SESSION (HttpOnly, SameSite=Lax)
Spring Boot 3.5 web layer (booking.web)       controllers only: no SQL, no business rules
   |  RequestIdFilter (request id in MDC and the response header), GlobalExceptionHandler (status mapping)
Railway services (booking.railway)            AuthService, SearchService, ReservationService, CancellationService, AdminService
   |  pure rule classes: RuleConfig, BookingWindow, FareCalculator, RefundCalculator, BookingValidator
   |  repositories: plain JDBC, manual transactions (no @Transactional)
Engine (booking.BookingService)               UNCHANGED: HOLD / CONSUME / CANCEL SQL and lockSlotsInOrder
   |  HikariCP pool (30 connections, 3 s connection timeout; session: Asia/Kolkata, lock_timeout 2 s,
   |  statement_timeout 5 s, idle_in_transaction_session_timeout 10 s)
PostgreSQL 17  (addsdb / addsdb_test / bookingdb)
```

The guarantees carried over from the engine:

- **One conditional UPDATE** checks availability and writes in the same statement. There is no read-then-write
  in Java. Multi-berth allocation uses `UPDATE slots ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED) RETURNING`,
  preferred berth type first, then any type.
- **Transactions** for confirm and cancel. Every multi-row path locks berth rows in ascending id through the one
  engine helper `lockSlotsInOrder`, so two transactions cannot deadlock on each other's berths.
- **Partial unique index** `one_confirmed_booking_per_slot` is the last line of defence: at most one CONFIRMED
  booking per berth. A cancelled row is kept as history and the berth can be booked again.
- **Database clock only** (`now()`, `localtimestamp`) for holds, Tatkal windows and refunds. No Java clock
  takes part in a decision.
- **Lazy hold expiry**: an expired hold is simply ignored by the next conditional UPDATE. No background job.
- **SQLState mapping**: 23505 is a duplicate (409). 40P01 and 55P03 are retried a bounded number of times,
  then the answer is 503. A pool timeout is also 503.

What ADDS adds on top:

- **Booking flow.** A hold creates a draft with a 300 s expiry. The user pays on **ADDS Pay**, a simulated
  payment gateway (`gateway.html`), with UPI, a card or net banking. Only published test values work, so no real
  details are ever typed:

  | Method | Test value | Simulated bank answer |
  |---|---|---|
  | UPI | `success@addspay` / `slow@addspay` | approved / approved after a few seconds (`adds.payment.slow-bank-ms`, default 4000) |
  | UPI | `nofunds@addspay`, `declined@addspay`, `timeout@addspay` | insufficient balance, declined, no answer |
  | Card | `4111 1111 1111 1111` / `4000 0000 0000 0077` | approved / approved slowly (cards always ask the OTP `123456`) |
  | Card | `4000 0000 0000 9995`, `...0002`, `...0119` | insufficient balance, declined, no answer |
  | Net banking | any of the 3 fictional banks | the mock bank page has Approve, Insufficient balance, Decline and Don't respond buttons |

  A decline keeps the hold, so the user can try another method; the third failed attempt closes the draft
  (FAILED). A bank timeout closes it as EXPIRED. Tatkal (every method) and cards need the demo OTP `123456`;
  three wrong OTPs block the payment. Every attempt that reaches the simulated bank is a row in `payments`
  (transaction id `ADP<yymmdd><8 digits>`, method, masked instrument, amount, status SUCCESS / FAILED / TIMEOUT /
  REVERSED); a REVERSED row means the bank said yes but the booking was refused (for example the hold had
  expired), so the simulated debit was given back. The ticket shows the payment. The older request shape
  (`outcome` = SUCCESS, FAILURE or TIMEOUT) still works unchanged for the tests and scripts. An approved payment
  runs the confirm transaction, which:
  1. re-checks the booking window with the database clock;
  2. locks the berths in order;
  3. locks the user row and recounts the monthly ticket limit;
  4. CONSUMEs each berth;
  5. writes the PNR, the reservation and one booking row per passenger.
- **Idempotency.** `POST /hold` and `POST /pay` need an `Idempotency-Key` header. The key row is claimed first
  in the transaction and the response is stored in the same transaction. A retry with the same key gets a
  byte-identical answer (R15).
- **Cancel and refund.** The refund preview and the cancel itself use the same pure `RefundCalculator` with
  the database clock. The slabs are: more than 72 h before departure, a flat charge; 72-24 h, 25%;
  24-8 h, 50% (at least the flat charge); under 8 h, nothing; confirmed Tatkal, nothing. All values come from
  `config_rules`.
- **Business rules** are rows in `config_rules`. Of the 54 rows, 38 are marked `needs_verify` (rules as of
  25 Nov 2026, to be verified). They are demo values, not official ones.

## API

| Method and path | What it does |
|---|---|
| `GET /api/health` | DB check, current database, server time, session settings |
| `POST /api/auth/register`, `POST /api/auth/login`, `POST /api/auth/logout`, `GET /api/me` | Accounts and sessions (BCrypt cost 10; only the SHA-256 of the session token is stored) |
| `POST /api/me/aadhaar-demo-verify` | Sets or clears the simulated Aadhaar flag (no Aadhaar data) |
| `GET /api/stations?q=` | Station autocomplete |
| `GET /api/trains/search?from=&to=&date=&quota=&class=` | Trains with live availability, fare and booking window |
| `GET /api/runs/{runId}/availability?class=&quota=` | One class on one run |
| `GET /api/runs/{runId}/berths?class=&quota=` | Coach/berth map: coach, berth number, berth type, AVAILABLE or TAKEN (read-only view; the hold decides) |
| `POST /api/reservations/hold` | Hold berths (Idempotency-Key). Without `seats`: auto-assign (berth preference first, SKIP LOCKED). With `seats: [{coach, berth}, ...]` (one per passenger, in passenger order): exactly those berths, held all-or-nothing through the engine HOLD; a berth not of this run/class/quota is 400 SEAT_INVALID, a berth taken meanwhile is 409 SEAT_TAKEN and nothing stays held |
| `POST /api/reservations/{draftId}/pay` | Simulated payment and confirm (Idempotency-Key). Gateway body: `{method: UPI\|CARD\|NETBANKING, upiId \| cardNumber \| bank + bankAction, otp}`; a decline is 402 with `retryable` and `attemptsLeft`, a wrong OTP is 403 OTP_INVALID with `otpAttemptsLeft`. Legacy body: `{outcome, otp}` |
| `GET /api/reservations/drafts/{draftId}` | A booking draft for the gateway page: fare, seconds left on the hold, attempts left, payment attempts so far, the test values (owner only) |
| `GET /api/reservations`, `GET /api/pnr/{pnr}` | Booking history and PNR status (owner only) |
| `GET /api/reservations/{pnr}/refund-preview?bookingIds=`, `POST /api/reservations/{pnr}/cancel` | Refund preview and full or partial cancel |
| `GET /api/admin/summary`, `/reservations`, `/runs`, `POST /api/admin/open-tatkal`, `POST /api/admin/reset` | Demo profile only, `X-Admin-Token` header. Reset refuses unless the database is `addsdb_test`. Lists show user ids only, no names or emails. |

## Tests

    mvn -q test

The suite runs against a real PostgreSQL. Test classes refuse any database except `addsdb_test`; no mocks or H2
are used for concurrency tests. Final run (1 Dec 2026, after Step 12): **116 tests, 0 failures, 0 errors, 4 skipped**.
The 4 skipped are the opt-in load and repeat tests below.

| Layer | What exists |
|---|---|
| Unit (pure rules) | BookingWindowTest (R10, 15), RefundCalculatorTest (R19, 14), FareCalculatorTest (12), BookingValidatorTest (18, incl. chosen-berth shape checks) |
| Unit (simulated bank) | PaymentSimulatorTest (every test value, masking, real-looking values refused) |
| Integration (real PostgreSQL) | RuleConfigTest (9), AuthServiceTest (9), SearchServiceTest (7), ReservationServiceTest (8), CancellationServiceTest (6), AdminServiceTest (2), SeatSelectionTest (6), R11, R13, R14, R15, R16, R20, R21 |
| End-to-end | curl probes of every endpoint against the running app (evidence/phase5-8-*-probes-*.log, step12a/12b, step13 probes); headless Edge click-through of the berth-map flow (step12a-browser-clickthrough-*.log) and of register, pop-up and login (step13-browser-clickthrough-*.log) |
| Load (opt-in) | LoadScenariosTest R12, R17, R18 and RepeatRunnerTest, through the service layer |

The opt-in runs (addsdb_test only; `-Dadds.evidence=true` writes a log to evidence/):

    mvn -q test "-Dtest=LoadScenariosTest" "-Dadds.r12=1000" "-Dadds.evidence=true"
    mvn -q test "-Dtest=LoadScenariosTest" "-Dadds.r17=true"
    mvn -q test "-Dtest=LoadScenariosTest" "-Dadds.r18=10000" "-Dadds.pool.timeout=120000"
    mvn -q test "-Dtest=RepeatRunnerTest" "-Dadds.repeat=100"

The engine's own regression scenarios run against `bookingdb`, for example:

    mvn -q compile exec:java "-Dexec.mainClass=booking.Scenario2Backstop"

Every evidence log ends with an INVARIANT line (berths with more than one CONFIRMED booking; must be 0 rows)
and a RESULT line.

## Test-case table

Machine for all ADDS runs: Windows 11, 12 logical CPUs, OpenJDK 21.0.13, PostgreSQL 17.11, one laptop.
The Scenario 1 evidence is from the team's first laptop (Java 21.0.12.1).

**Engine regression (bookingdb, unchanged; scenario numbers are fixed)**

| ID | Scenario | Expected | Actual | Evidence | Result |
|---|---|---|---|---|---|
| 1 | Baseline defect, index absent | more than one CONFIRMED on one slot | 20 of 20 told CONFIRMED | scenario1-baseline-20261110-134631.log | defect reproduced (**meant to fail**) |
| - | RaceTrace (3 users READ/WRITE/COMMIT) | interleaving visible | 3 of 3 confirmed on slot 1 | race-trace-20261110-134733.log | defect shown (meant to fail) |
| 2 | Backstop alone | 1 success, rest 23505 | 1 success, 19 x 23505, invariant 0 | scenario2-backstop-20261201-*.log (latest is the final run) | PASS |
| 3 | Hold contention | HELD=1, UNAVAILABLE=19 | as expected | scenario3-hold-contention-20261118-082219.log | PASS |
| 4 | Confirm contention | CONFIRMED=1, REJECTED_HOLD_EXPIRED=19 | as expected | scenario4-confirm-contention-20261118-083904.log | PASS |
| 5 | Expiry (5 s hold, 7 s wait) | B held after expiry, A's late confirm rejected | as expected | scenario5-expiry-20261101-114206.log | PASS |
| 6 | Different slots | 6 of 6 | 6 of 6 | scenario6-different-slots-20261101-114812.log | PASS |
| 7 | Durability | booking present after restart | 1 confirmed row | scenario7-durability-after.log | PASS: survived a service stop and restart (not shown to be an abrupt crash) |
| 8 | Lock order | control 40P01; ordered 10 of 10 | as expected | scenario8-lock-order-20261101-114512.log | PASS |
| 9 | Atomicity (forced 23503) | slot AVAILABLE, 0 bookings | as expected | scenario9-atomicity-20261101-115129.log | PASS |
| - | CancelTest, ModifyTest | as specified | as expected | cancel-test-20261101-113440.log, modify-test-20261101-114237.log | PASS |

**ADDS railway scenarios (addsdb_test)**

| ID | Scenario | Expected | Actual | Evidence | Result |
|---|---|---|---|---|---|
| R10 | Tatkal window boundaries (pure) | exact boundaries | 15 unit tests | BookingWindowTest | PASS |
| R11 | Multi-passenger hold contention: 30 users x 3 berths of 2A, 34 free | no berth twice, success holds exactly n | 11 held (33 distinct berths), 19 x 409, 0 spurious | r11-hold-contention-20261201-134330.log | PASS |
| R12 | Tatkal surge, 1 berth each, M=126 | confirmed = M, invariant 0, other 0 | N=1000: 126/126. N=10000: 122/126 with the app's 3 s pool timeout (4 payments got 503), 126/126 with a 120 s timeout | r12-tatkal-surge-*.log | PASS (invariant 0, other 0 in every run) |
| R13 | Cancel versus 10 holds on the freed berth, 5 rounds | at most 1 new holder, history kept | 1 per round, 5 cancelled rows kept, 24/24 rebooked | r13-cancel-vs-hold-20261201-134824.log | PASS |
| R14 | Payment failure and timeout | no booking row, berths free after expiry, FAILED/EXPIRED | as expected; late success 409 | r14-payment-failure-20261201-134331.log | PASS |
| R15 | 20 parallel holds + 20 parallel pays, same keys | one reservation, identical answers | 1 draft, 1 reservation, distinct answers = 1 | r15-idempotency-20261201-134338.log | PASS |
| R16 | Opposite lock order | control 40P01, ordered no deadlock | control one 40P01; ordered 10 of 10 | r16-lock-order-20261201-134339.log | PASS |
| R17 | Pool exhaustion: 300 holds through 5 connections, 250 ms timeout | bounded 503s, no corruption | 19 held, 281 x 503, 0 other; held berths = draft berths | r17-pool-exhaustion-20261201-140420.log | PASS |
| R18 | Load test 100 / 1000 / 10000 | measured counts only | see next section | r18-load-*.log | invariant 0 and other 0 in all 5 runs |
| R19 | Refund slabs and Tatkal no refund (pure) | exact values | 14 unit tests | RefundCalculatorTest | PASS |
| R20 | Chosen-berth race: two users pick the same berth at the same instant, 20 rounds; plus 10 rounds of overlapping 2-berth sets | exactly one winner, other 409 SEAT_TAKEN with no partial hold, invariant 0 | 30 of 30 rounds; 4 winners paid; invariant 0 | r20-seat-race-20261201-163133.log | PASS |
| R21 | ADDS Pay test gateway: decline then retry, 3 failed attempts, 3 wrong OTPs, bank timeout, net banking, slow bank, replayed decline, legacy outcomes | decline keeps the hold; limits close the draft with no booking; one payments row per attempt; SUCCESS row tied to the PNR | 8 of 8 in a cloud test run (PostgreSQL 16, 17 Dec 2026) | R21PaymentGatewayTest | PASS (still to be re-run on this laptop) |
| Seats | Chosen berths: 400 for a berth of another quota/class/run or a bad shape, 409 + no partial hold when one berth of the set is taken, booked in passenger order | as stated | 6 integration tests + 5 unit tests | SeatSelectionTest, BookingValidatorTest | PASS |
| Repeat | R11, R12 (200 users), R13, R15, R16, 100 times each, reset before every iteration | 100 of 100 | 100 of 100 for each; invariant 0 in 100 of 100 iterations | repeat-runner-100-20261201-140842.log | PASS (**measured**) |
| API | curl probes, success and error cases | statuses as expected | phase5: 27 OK, phase6: 19 OK, phase7: 16 OK, phase8: 26 OK, step12a seat selection: 22 OK, step12b wording (curl + headless Edge): 39 OK | phase5..8-*-probes-*.log, step12a-seat-selection-probes-20261201-163313.log, step12b-wording-probes-20261201-164403.log | PASS |

The old 5 Nov run with 1000 raw connections (`scenario2-large-20261105-152837.log`: 1 success, 249 rejected,
750 CONN-08001, invariant held) is kept as honest evidence of the failure mode that the bounded pool removes (R17).

## Load test (measured on this laptop)

All runs: addsdb_test, **service layer, not HTTP** (no Tomcat and no BCrypt login in the measured path), one
virtual thread per user, all released by one start gate, through a pool of 30 connections. Never 10,000
database connections; `max_connections` was not changed.

Workload per user: search, then hold 1-2 GENERAL berths on 3 trains x 3 dates x SL/3A/2A (4,275 berths in total).
Then 90% pay SUCCESS, 5% simulate a FAILURE, and 5% never pay.

| Users | Pool timeout | Confirmed | Held, not paid | 409 | 503 | Other | Duration | p50 / p95 / p99 (all requests) | Invariant |
|---|---|---|---|---|---|---|---|---|---|
| 100 | 3 s (app setting) | 91 | 4 | 0 | 0 | 0 | 1.5 s | 344 / 918 / 1173 ms | 0 rows |
| 1,000 | 3 s | 721 | 38 | 92 | 239 | 0 | 5.1 s | 1468 / 3034 / 3046 ms | 0 rows |
| 1,000 | 30 s (tuned) | 783 | 45 | 130 | 0 | 0 | 5.1 s | 1320 / 3458 / 4282 ms | 0 rows |
| 10,000 | 3 s | 505 | 42 | 67 | 17,927 | 0 | 8.4 s | 3140 / 3764 / 3995 ms | 0 rows |
| 10,000 | 120 s (tuned) | 2,543 | 150 | 7,165 | 0 | 0 | 23.6 s | 7350 / 18731 / 22774 ms | 0 rows |

How to read it: with the app's 3 s connection timeout, overload turns into quick "busy, try again" (503) answers.
With a long timeout, every request is served, but the slowest users wait about 20 s. The pool stays bounded
either way. No booking is ever lost or doubled, and the database rows match the answers the users got.
The app keeps 3 s; the choice is a UX decision. No throughput figure is claimed. These are single-laptop
measurements, not benchmarks.

## Which data is real and which is synthetic

| Data | Real or synthetic | Source / note |
|---|---|---|
| Station codes, names, zones (182) | **Real, but from 2016** | DataMeet railways `stations.json`, CC0; cleaned by `booking.data.StationCleaner`; 122 zones filled from `data/major_stations.csv`. Details and checksum in docs/data-sources.md. |
| Trains (ADX01-ADX07, ADD01-ADD03, "ADDS Express n") | Synthetic | Obviously generated names and numbers |
| Timetables, stops, distances, run dates | Synthetic | `sql/adds_generate.sql` |
| Coaches and berths (455,080), Tatkal share | Synthetic | Generated layouts per class |
| Fares | Synthetic | Demo formula in `config_rules`, not an official fare |
| Users (demo1-5, 10,000 load users) | Synthetic | `.invalid` email domain |
| Booking rules (window, limits, refund slabs, Tatkal charges) | Demo configuration | `config_rules`; 38 of 54 marked `needs_verify` |
| Payment, Aadhaar, OTP | Simulated | No money moves, no Aadhaar data, OTP is always 123456. ADDS Pay accepts only published test UPI IDs and card numbers; only the last 4 digits of a test card are stored. The 3 banks are fictional. |

## Disclosures and limitations

- This is a demo. Every page carries a one-line footer: "ADDS is a student project with synthetic data. Payments,
  Aadhaar and OTP are simulated." The payment, Aadhaar-verify and OTP screens say "Simulated. Do not enter real
  card, bank, Aadhaar or phone details." The ticket card says "Not a valid travel document" (the API still returns
  the notice "DEMO - not a valid travel document"). The yellow top-of-page demo banner, the "Railway reservation
  demo" tagline and the "(demo)" labels in titles and navigation were removed in Step 12b at the user's request.
- The station list is from 2016 and is not an official or current list.
- Rules are a demo configuration (rules as of 25 Nov 2026), and many are marked "to be verified".
- The load tests call the service layer, not HTTP. The HTTP layer is covered by curl probes only.
- The frontend was checked with curl (pages served, footer present, no third-party branding) and a script-balance
  check. Every page was loaded in headless Microsoft Edge with no script errors, and the berth-map flow (pick,
  someone else takes a berth, 409 and refreshed map, pick again, hold, review) was driven in headless Edge
  (step12a-browser-clickthrough-*.log), as were register, the "Successfully registered" pop-up and login
  (step13-browser-clickthrough-*.log). The full General and Tatkal flows including payment, and the register and
  login pages, were **not clicked through by a person**; the team should do one end-to-end click-through before a demo.
- Fairness: exactly one winner per berth every time, but the winner is not predictable or fair. There is no
  waitlist (Phase 10 was optional and was not built).
- Engine test aids: the 50 ms sleep in Scenario 1 widens the race window on purpose.
- Scenario 7 shows survival of a PostgreSQL service stop and restart, not an abrupt crash.

## Viewing the database

    $env:PGPASSWORD = $env:DB_PASSWORD
    psql -w -U booking_app -h localhost -d addsdb

Useful queries:

    -- the invariant: must return 0
    SELECT count(*) FROM (SELECT slot_id FROM bookings WHERE status = 'CONFIRMED'
                          GROUP BY slot_id HAVING count(*) > 1) d;
    SELECT pnr, status, total_fare, created_at FROM reservations ORDER BY id DESC LIMIT 20;
    SELECT state, count(*) FROM booking_drafts GROUP BY state;
    SELECT key, value, needs_verify FROM config_rules ORDER BY key;

pgAdmin works too: connect to localhost:5432 as `booking_app`. With the demo profile, the admin page
(http://localhost:8080/admin.html) shows the invariant, the row counts and the latest reservations.
