package booking.railway;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;

/**
 * The only clock the railway rules use: the DATABASE clock (Master Prompt 5.2 rule 4). Every pooled
 * connection runs with session time zone Asia/Kolkata, so localtimestamp is IST wall time, the same
 * kind of value as slots.held_until (TIMESTAMP without zone). Inside a transaction it is the
 * transaction start time, like now().
 */
public final class DbClock {

    private DbClock() {
    }

    public static LocalDateTime now(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT localtimestamp");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getObject(1, LocalDateTime.class);
        }
    }
}
