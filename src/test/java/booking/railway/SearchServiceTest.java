package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Connection;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Phase 5 search against addsdb_test (after a reset: every berth free). */
class SearchServiceTest {

    private static SearchService search;
    private static LocalDate runDate;

    @BeforeAll
    static void setUp() throws Exception {
        TestDb.reset();
        search = new SearchService(TestDb.dataSource(), new RunRepository(), new RulesProvider(TestDb.dataSource()));
        try (Connection c = TestDb.dataSource().getConnection()) {
            runDate = DbClock.now(c).toLocalDate().plusDays(10);
        }
    }

    private static SearchService.TrainResult adx01(SearchService.SearchResult r) {
        return r.trains().stream().filter(t -> t.trainNo().equals("ADX01")).findFirst().orElseThrow();
    }

    @Test
    void finds_ADX01_NDLS_to_PNBE_withFareAndAvailability() throws Exception {
        SearchService.SearchResult r = search.search("NDLS", "PNBE", runDate, "GENERAL", null);
        SearchService.TrainResult t = adx01(r);
        assertEquals(1000, t.distanceKm());
        assertEquals(runDate, t.runDate());
        assertEquals(runDate.atTime(20, 0), t.departure());
        assertEquals(runDate.plusDays(1).atTime(10, 0), t.arrival());
        assertEquals(14 * 60, t.durationMinutes());
        SearchService.ClassOffer sl = t.classes().stream().filter(o -> o.classCode().equals("SL")).findFirst().orElseThrow();
        assertEquals("AVAILABLE-306", sl.availability());
        assertEquals(new BigDecimal("620.00"), sl.fare().total());   // 1000 x 0.60 + 20, no GST
        assertTrue(sl.bookable());
        assertEquals("OPEN", sl.window());
    }

    @Test
    void boardingAtAnIntermediateStopUsesThatStopsDate() throws Exception {
        // ADX01 reaches CNB at 01:30 next day (day_offset 1): searching that date finds the run of runDate.
        SearchService.SearchResult r = search.search("CNB", "PNBE", runDate.plusDays(1), "GENERAL", "3A");
        SearchService.TrainResult t = adx01(r);
        assertEquals(runDate, t.runDate());
        assertEquals(560, t.distanceKm());
        assertEquals(1, t.classes().size());
        assertEquals("3A", t.classes().get(0).classCode());
    }

    @Test
    void wrongDirectionFindsNothing() throws Exception {
        assertTrue(search.search("PNBE", "NDLS", runDate, "GENERAL", null).trains().stream()
                .noneMatch(t -> t.trainNo().equals("ADX01")));
    }

    @Test
    void tatkalSearchTenDaysAheadIsNotYetOpenAnd1AIsNotOffered() throws Exception {
        SearchService.TrainResult t = adx01(search.search("NDLS", "PNBE", runDate, "TATKAL", null));
        SearchService.ClassOffer sl = t.classes().stream().filter(o -> o.classCode().equals("SL")).findFirst().orElseThrow();
        assertEquals("NOT_YET_OPEN", sl.window());
        assertFalse(sl.bookable());
        assertEquals(runDate.minusDays(1).atTime(11, 0), sl.opensAt());
        assertEquals("AVAILABLE-126", sl.availability());
        SearchService.ClassOffer first = t.classes().stream().filter(o -> o.classCode().equals("1A")).findFirst().orElseThrow();
        assertEquals("NOT OFFERED", first.availability());
        assertNull(first.fare());
    }

    @Test
    void availabilityEndpointCountsAndValidates() throws Exception {
        int runId = adx01(search.search("NDLS", "PNBE", runDate, "GENERAL", null)).runId();
        SearchService.ClassOffer o = search.availability(runId, "2A", "GENERAL");
        assertEquals(34, o.available());
        assertEquals(404, assertThrows(ApiException.class, () -> search.availability(999999, "SL", "GENERAL")).status());
        assertEquals(404, assertThrows(ApiException.class, () -> search.availability(runId, "CC", "GENERAL")).status());
        assertEquals(400, assertThrows(ApiException.class, () -> search.availability(runId, "EC", "GENERAL")).status());
    }

    @Test
    void badInputsAre400() {
        assertEquals(400, assertThrows(ApiException.class, () -> search.search("ndls", "PNBE", runDate, null, null)).status());
        assertEquals(400, assertThrows(ApiException.class, () -> search.search("NDLS", "NDLS", runDate, null, null)).status());
        assertEquals(400, assertThrows(ApiException.class, () -> search.search("NDLS", "PNBE", runDate, "LADIES", null)).status());
        assertEquals(400, assertThrows(ApiException.class, () -> search.search("NDLS", "PNBE", null, null, null)).status());
        assertEquals(400, assertThrows(ApiException.class, () -> search.stations("")).status());
    }

    @Test
    void stationAutocompleteTreatsWildcardsLiterally() throws Exception {
        List<RunRepository.Station> s = search.stations("NDLS");
        assertEquals("NDLS", s.get(0).code());
        assertTrue(search.stations("%").isEmpty());
        assertTrue(search.stations("_").isEmpty());
    }
}
