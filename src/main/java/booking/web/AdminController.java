package booking.web;

import booking.railway.AdminService;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Demo admin API (profile "demo" only, X-Admin-Token header). No SQL here. */
@RestController
@Profile("demo")
public class AdminController {

    public record TatkalRequest(Integer runId, Integer minutes) {
    }

    private static final String HEADER = "X-Admin-Token";
    private final AdminService admin;

    public AdminController(AdminService admin) {
        this.admin = admin;
    }

    @GetMapping("/api/admin/summary")
    public Map<String, Object> summary(@RequestHeader(name = HEADER, required = false) String t) throws SQLException {
        admin.requireAdmin(t);
        return admin.summary();
    }

    @GetMapping("/api/admin/reservations")
    public List<Map<String, Object>> recent(@RequestHeader(name = HEADER, required = false) String t,
                                            @RequestParam(name = "limit", defaultValue = "20") int limit) throws SQLException {
        admin.requireAdmin(t);
        return admin.recent(limit);
    }

    @GetMapping("/api/admin/runs")
    public List<Map<String, Object>> runs(@RequestHeader(name = HEADER, required = false) String t,
                                          @RequestParam("trainNo") String trainNo) throws SQLException {
        admin.requireAdmin(t);
        return admin.runs(trainNo);
    }

    @PostMapping("/api/admin/open-tatkal")
    public Map<String, Object> openTatkal(@RequestHeader(name = HEADER, required = false) String t,
                                          @RequestBody TatkalRequest r) throws SQLException {
        admin.requireAdmin(t);
        if (r == null || r.runId() == null) {
            throw booking.railway.ApiException.badRequest("RUN_REQUIRED", "runId is required.");
        }
        return admin.openTatkal(r.runId(), r.minutes() == null ? 30 : r.minutes());
    }

    @PostMapping("/api/admin/reset")
    public Map<String, Object> reset(@RequestHeader(name = HEADER, required = false) String t) throws SQLException {
        admin.requireAdmin(t);
        return admin.reset();
    }
}
