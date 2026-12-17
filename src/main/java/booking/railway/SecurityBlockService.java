package booking.railway;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Account locks and IP blocks (table security_blocks) and counter resets (login_counter_resets).
 * A block is active while unblocked_at IS NULL and (expires_at IS NULL or expires_at > now()), by the DB clock.
 * Nothing here deletes rows: an unblock sets unblocked_at and writes a counter reset, so history is kept.
 * IP values are compared as host(inet), so "::1" and "0:0:0:0:0:0:0:1" are the same address.
 */
@Service
public class SecurityBlockService {

    public static final String ACCOUNT = "ACCOUNT";
    public static final String IP = "IP";
    public static final String AUTOMATIC = "AUTOMATIC";
    public static final String MANUAL = "MANUAL";

    private static final Logger log = LoggerFactory.getLogger(SecurityBlockService.class);
    private static final String ACTIVE = "unblocked_at IS NULL AND (expires_at IS NULL OR expires_at > now())";

    private final DataSource dataSource;

    public SecurityBlockService(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** One block row; secondsLeft is null for a block without expiry. */
    public record Block(long id, String type, String value, String reason, String source, OffsetDateTime createdAt,
                        OffsetDateTime expiresAt, Integer secondsLeft) {
    }

    /** SQL for the stored form of a value: host(inet) for IPs, the normalised email for accounts. */
    static String valueSql(String type) {
        return IP.equals(type) ? "host(?::inet)" : "?";
    }

    static String normalizeEmail(String email) {
        String e = email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
        return e.length() > 254 ? e.substring(0, 254) : e;
    }

    private static final String COLS = "id, block_type, value, reason, source, created_at, expires_at, "
            + "CASE WHEN expires_at IS NULL THEN NULL ELSE GREATEST(1, ceil(extract(epoch FROM expires_at - now())))::int END";

    private static Block read(ResultSet rs) throws SQLException {
        OffsetDateTime created = rs.getObject(6, OffsetDateTime.class);
        OffsetDateTime expires = rs.getObject(7, OffsetDateTime.class);
        int left = rs.getInt(8);
        Integer secondsLeft = rs.wasNull() ? null : left;
        return new Block(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                created, expires, secondsLeft);
    }

    /** The active block for (type, value) that lasts longest, if any. */
    public Optional<Block> active(Connection c, String type, String value) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + COLS + " FROM security_blocks WHERE block_type = ? AND value = "
                + valueSql(type) + " AND " + ACTIVE + " ORDER BY expires_at DESC NULLS FIRST LIMIT 1")) {
            ps.setString(1, type);
            ps.setString(2, value);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    /** Inserts a block. minutes null = no expiry. */
    public Block create(Connection c, String type, String value, String reason, String source, Integer minutes)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO security_blocks (block_type, value, reason, source, expires_at) "
                + "VALUES (?, " + valueSql(type) + ", ?, ?, CASE WHEN ?::int IS NULL THEN NULL ELSE now() + make_interval(mins => ?::int) END) "
                + "RETURNING " + COLS)) {
            ps.setString(1, type);
            ps.setString(2, value);
            ps.setString(3, reason);
            ps.setString(4, source);
            ps.setObject(5, minutes);
            ps.setObject(6, minutes);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                Block b = read(rs);
                // The IP is logged (needed to act on it); an email is not, only the block id.
                if (IP.equals(type)) {
                    log.warn("event=IP_BLOCKED block_id={} ip={} source={} minutes={}", b.id(), b.value(), source, minutes);
                } else {
                    log.warn("event=ACCOUNT_LOCKED block_id={} source={} minutes={}", b.id(), source, minutes);
                }
                return b;
            }
        }
    }

    public List<Block> listActive() throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT " + COLS + " FROM security_blocks WHERE " + ACTIVE + " ORDER BY created_at DESC, id DESC")) {
            List<Block> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(read(rs));
                }
            }
            return out;
        }
    }

    /** Admin: manual IP block with a reason and an optional expiry in minutes. */
    public Block blockIpManually(String ip, String reason, Integer minutes) throws SQLException {
        String n = IpAddresses.normalize(ip);
        if (n == null) {
            throw ApiException.badRequest("IP_INVALID", "Enter a single IPv4 or IPv6 address.");
        }
        String r = reason == null ? "" : reason.trim();
        if (r.isEmpty() || r.length() > 200) {
            throw ApiException.badRequest("REASON_INVALID", "Reason: 1 to 200 characters.");
        }
        if (minutes != null && (minutes < 1 || minutes > 525_600)) {
            throw ApiException.badRequest("MINUTES_INVALID", "Expiry: 1 to 525600 minutes, or empty for no expiry.");
        }
        try (Connection c = dataSource.getConnection()) {
            return create(c, IP, n, r, MANUAL, minutes);
        }
    }

    /** Admin: lifts one active block by id and restarts the counters of its value. 404 if no such active block. */
    public Block unblockById(long id, String by) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                Block b;
                try (PreparedStatement ps = c.prepareStatement("UPDATE security_blocks SET unblocked_at = now(), unblocked_by = ? "
                        + "WHERE id = ? AND " + ACTIVE + " RETURNING " + COLS)) {
                    ps.setString(1, by);
                    ps.setLong(2, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw ApiException.notFound("Active block");
                        }
                        b = read(rs);
                    }
                }
                resetCounters(c, b.type(), b.value(), by);
                c.commit();
                log.info("event=UNBLOCKED block_id={} type={} by={}", b.id(), b.type(), by);
                return b;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    /**
     * Lifts every active block of (type, value) and restarts that value's counters, even when nothing was blocked.
     * Returns how many blocks were lifted. Used by the tests; scripts/adds-unblock.ps1 runs the same SQL.
     */
    public int unblock(String type, String value, String by) throws SQLException {
        String v = ACCOUNT.equals(type) ? normalizeEmail(value) : value;
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                int n;
                try (PreparedStatement ps = c.prepareStatement("UPDATE security_blocks SET unblocked_at = now(), unblocked_by = ? "
                        + "WHERE block_type = ? AND value = " + valueSql(type) + " AND " + ACTIVE)) {
                    ps.setString(1, by);
                    ps.setString(2, type);
                    ps.setString(3, v);
                    n = ps.executeUpdate();
                }
                resetCounters(c, type, v, by);
                c.commit();
                return n;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    void resetCounters(Connection c, String type, String value, String by) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO login_counter_resets (reset_type, value, reset_by) VALUES (?, "
                + valueSql(type) + ", ?)")) {
            ps.setString(1, type);
            ps.setString(2, value);
            ps.setString(3, by);
            ps.executeUpdate();
        }
    }

    /**
     * SQL expression (2 parameters: type-specific value twice) for the latest moment a block on the value was created
     * or lifted, or its counters were reset. Counters only count after it, so a lock never extends itself and an
     * unblock gives a clean slate.
     */
    static String lastResetSql(String type) {
        String v = valueSql(type);
        return "(SELECT max(t) FROM (SELECT GREATEST(created_at, unblocked_at) AS t FROM security_blocks WHERE block_type = '"
                + type + "' AND value = " + v + " UNION ALL SELECT reset_at FROM login_counter_resets WHERE reset_type = '"
                + type + "' AND value = " + v + ") x)";
    }
}
