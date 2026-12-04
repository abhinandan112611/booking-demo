package booking.railway;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import org.springframework.stereotype.Repository;

/** SQL for users and sessions. Values reach SQL only as bound parameters. */
@Repository
public class AuthRepository {

    /** Row needed to check a login. passwordHash may be null (load-test users cannot log in). */
    public record LoginRow(int id, String passwordHash) {
    }

    public int insertUser(Connection c, String name, String email, String mobile, String passwordHash) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO users (name, email, mobile, password_hash) VALUES (?, ?, ?, ?) RETURNING id")) {
            ps.setString(1, name);
            ps.setString(2, email);
            ps.setString(3, mobile);
            ps.setString(4, passwordHash);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    public Optional<LoginRow> findLogin(Connection c, String email) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, password_hash FROM users WHERE lower(email) = lower(?)")) {
            ps.setString(1, email);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new LoginRow(rs.getInt(1), rs.getString(2))) : Optional.empty();
            }
        }
    }

    public void insertSession(Connection c, String tokenHash, int userId, int hours) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO sessions (token_hash, user_id, expires_at) VALUES (?, ?, now() + make_interval(hours => ?))")) {
            ps.setString(1, tokenHash);
            ps.setInt(2, userId);
            ps.setInt(3, hours);
            ps.executeUpdate();
        }
    }

    /** The user of a live (not expired) session, by the DB clock. */
    public Optional<CurrentUser> findSessionUser(Connection c, String tokenHash) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT u.id, u.name, u.email, u.aadhaar_verified FROM sessions s JOIN users u ON u.id = s.user_id "
              + "WHERE s.token_hash = ? AND s.expires_at > now()")) {
            ps.setString(1, tokenHash);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next()
                        ? Optional.of(new CurrentUser(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getBoolean(4)))
                        : Optional.empty();
            }
        }
    }

    public void deleteSession(Connection c, String tokenHash) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM sessions WHERE token_hash = ?")) {
            ps.setString(1, tokenHash);
            ps.executeUpdate();
        }
    }

    public void setAadhaarVerified(Connection c, int userId, boolean verified) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE users SET aadhaar_verified = ? WHERE id = ?")) {
            ps.setBoolean(1, verified);
            ps.setInt(2, userId);
            ps.executeUpdate();
        }
    }
}
