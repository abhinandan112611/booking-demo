package booking.web;

import booking.railway.RunRepository;
import booking.railway.SearchService;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Station autocomplete, train search and per-class availability (Master Prompt 8.2, 9.4). Public. */
@RestController
public class SearchController {

    private final SearchService search;

    public SearchController(SearchService search) {
        this.search = search;
    }

    @GetMapping("/api/stations")
    public List<RunRepository.Station> stations(@RequestParam("q") String q) throws SQLException {
        return search.stations(q);
    }

    @GetMapping("/api/trains/search")
    public SearchService.SearchResult trains(@RequestParam("from") String from, @RequestParam("to") String to,
                                             @RequestParam("date") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                             @RequestParam(name = "quota", required = false) String quota,
                                             @RequestParam(name = "class", required = false) String cls) throws SQLException {
        return search.search(from, to, date, quota, cls);
    }

    @GetMapping("/api/runs/{runId}/availability")
    public SearchService.ClassOffer availability(@PathVariable("runId") int runId, @RequestParam("class") String cls,
                                                 @RequestParam(name = "quota", required = false) String quota)
            throws SQLException {
        return search.availability(runId, cls, quota);
    }

    @GetMapping("/api/runs/{runId}/berths")
    public java.util.Map<String, Object> berths(@PathVariable("runId") int runId, @RequestParam("class") String cls,
                                                @RequestParam(name = "quota", required = false) String quota)
            throws SQLException {
        return search.berthMap(runId, cls, quota);
    }
}
