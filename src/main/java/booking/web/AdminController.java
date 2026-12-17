package booking.web;

import booking.railway.AdminService;
import booking.railway.LoginProtectionSettings;
import booking.railway.SecurityBlockService;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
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

    /** Manual IP block: reason required, minutes optional (empty = until unblocked). */
    public record BlockRequest(String ip, String reason, Integer minutes) {
    }

    private static final String HEADER = "X-Admin-Token";
    private final AdminService admin;
    private final SecurityBlockService blocks;
    private final LoginProtectionSettings loginSettings;

    public AdminController(AdminService admin, SecurityBlockService blocks, LoginProtectionSettings loginSettings) {
        this.admin = admin;
        this.blocks = blocks;
        this.loginSettings = loginSettings;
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

    /** Active account locks and IP blocks (reason, source, time left) and the limits in force. */
    @GetMapping("/api/admin/blocks")
    public Map<String, Object> blocks(@RequestHeader(name = HEADER, required = false) String t) throws SQLException {
        admin.requireAdmin(t);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("blocks", blocks.listActive());
        out.put("limits", loginSettings);
        return out;
    }

    @PostMapping("/api/admin/blocks")
    public SecurityBlockService.Block block(@RequestHeader(name = HEADER, required = false) String t,
                                            @RequestBody BlockRequest r) throws SQLException {
        admin.requireAdmin(t);
        if (r == null) {
            throw booking.railway.ApiException.badRequest("IP_INVALID", "Enter a single IPv4 or IPv6 address.");
        }
        return blocks.blockIpManually(r.ip(), r.reason(), r.minutes());
    }

    /** Lifts one active lock/block and restarts the counters for its email or IP (attempt history is kept). */
    @PostMapping("/api/admin/blocks/{id}/unblock")
    public SecurityBlockService.Block unblock(@RequestHeader(name = HEADER, required = false) String t,
                                              @PathVariable("id") long id) throws SQLException {
        admin.requireAdmin(t);
        return blocks.unblockById(id, "admin");
    }
}
