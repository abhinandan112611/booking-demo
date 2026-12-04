package booking.railway;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * Supplies the current config_rules snapshot. Reloaded at most every 30 seconds so a changed rule is
 * picked up without a restart; the cache only saves a 54-row read and plays no part in booking
 * correctness (that is done by PostgreSQL row locks and the partial unique index).
 */
@Component
public class RulesProvider {

    private static final long TTL_NANOS = 30_000_000_000L;

    private record Cached(RuleConfig rules, long loadedAt) {
    }

    private final DataSource dataSource;
    private volatile Cached cached;

    public RulesProvider(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public RuleConfig get() throws SQLException {
        Cached c = cached;
        long now = System.nanoTime();
        if (c == null || now - c.loadedAt() > TTL_NANOS) {
            try (Connection conn = dataSource.getConnection()) {
                c = new Cached(RuleConfig.load(conn).requireComplete(), now);
            }
            cached = c;
        }
        return c.rules();
    }
}
