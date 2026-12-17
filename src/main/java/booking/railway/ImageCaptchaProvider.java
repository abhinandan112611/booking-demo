package booking.railway;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Self-hosted image CAPTCHA drawn with the JDK only (java.awt in headless mode + ImageIO PNG): works offline,
 * no third-party account, no extra dependency. Stored per challenge: a random salt and SHA-256(salt + ":" +
 * lower-cased answer), never the answer. Single use (consumed by any check, right or wrong), expires after
 * captchaTtlSeconds, bound to the IP that asked for it.
 */
@Component
public class ImageCaptchaProvider implements CaptchaProvider {

    /** No 0/O, 1/I/L: easy to tell apart. Checked case-insensitively. */
    static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final Pattern UUID_TEXT = Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final String[] FONTS = {Font.SANS_SERIF, Font.SERIF, Font.MONOSPACED};
    private static final int W = 200;
    private static final int H = 70;

    static {
        if (System.getProperty("java.awt.headless") == null) {
            System.setProperty("java.awt.headless", "true");
        }
    }

    private final SecureRandom random = new SecureRandom();
    private final LoginProtectionSettings settings;
    private final Supplier<String> textSource;

    @Autowired
    public ImageCaptchaProvider(LoginProtectionSettings settings) {
        this(settings, null);
    }

    /** Tests pass a fixed text source so they know the answer. */
    ImageCaptchaProvider(LoginProtectionSettings settings, Supplier<String> textSource) {
        this.settings = settings;
        this.textSource = textSource != null ? textSource : this::randomText;
    }

    @Override
    public String name() {
        return "image";
    }

    private String randomText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < settings.captchaLength(); i++) {
            sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    static String hash(String salt, String answer) {
        try {
            String norm = answer.trim().toLowerCase(Locale.ROOT);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((salt + ":" + norm).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public Challenge create(Connection c, String clientIp) throws SQLException {
        // Housekeeping: challenges that expired more than an hour ago are useless (attempt history is elsewhere).
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM captcha_challenges WHERE expires_at < now() - interval '1 hour'")) {
            ps.executeUpdate();
        }
        String text = textSource.get();
        UUID id = UUID.randomUUID();
        byte[] s = new byte[16];
        random.nextBytes(s);
        String salt = HexFormat.of().formatHex(s);
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO captcha_challenges (id, salt, answer_hash, client_ip, expires_at) "
                + "VALUES (?, ?, ?, ?::inet, now() + make_interval(secs => ?))")) {
            ps.setObject(1, id);
            ps.setString(2, salt);
            ps.setString(3, hash(salt, text));
            ps.setString(4, clientIp);
            ps.setInt(5, settings.captchaTtlSeconds());
            ps.executeUpdate();
        }
        String png = Base64.getEncoder().encodeToString(draw(text));
        return new Challenge(name(), id.toString(), "data:image/png;base64," + png, settings.captchaTtlSeconds());
    }

    @Override
    public boolean verifyAndConsume(Connection c, String captchaId, String answer, String clientIp) throws SQLException {
        if (captchaId == null || !UUID_TEXT.matcher(captchaId).matches() || answer == null
                || answer.isBlank() || answer.length() > 32) {
            return false;
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE captcha_challenges SET used_at = now() "
                + "WHERE id = ?::uuid AND used_at IS NULL "
                + "RETURNING salt, answer_hash, expires_at > now(), client_ip IS NULL OR client_ip = ?::inet")) {
            ps.setString(1, captchaId);
            ps.setString(2, clientIp);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !rs.getBoolean(3) || !rs.getBoolean(4)) {
                    return false;
                }
                byte[] want = rs.getString(2).getBytes(StandardCharsets.US_ASCII);
                byte[] got = hash(rs.getString(1), answer).getBytes(StandardCharsets.US_ASCII);
                return MessageDigest.isEqual(want, got);
            }
        }
    }

    /** PNG of the text: tilted letters in several fonts and colours over noise lines and dots. */
    byte[] draw(String text) {
        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(new Color(240 + random.nextInt(16), 244 + random.nextInt(12), 240 + random.nextInt(16)));
            g.fillRect(0, 0, W, H);
            for (int i = 0; i < 6; i++) {
                g.setColor(new Color(120 + random.nextInt(100), 120 + random.nextInt(100), 120 + random.nextInt(100)));
                g.setStroke(new BasicStroke(1f + random.nextFloat() * 1.5f));
                g.drawLine(random.nextInt(W), random.nextInt(H), random.nextInt(W), random.nextInt(H));
            }
            int step = (W - 20) / Math.max(1, text.length());
            for (int i = 0; i < text.length(); i++) {
                Font f = new Font(FONTS[random.nextInt(FONTS.length)], Font.BOLD, 32 + random.nextInt(8));
                AffineTransform t = new AffineTransform();
                t.rotate((random.nextDouble() - 0.5) * 0.7);
                g.setFont(f.deriveFont(t));
                g.setColor(new Color(random.nextInt(90), random.nextInt(90), 60 + random.nextInt(100)));
                g.drawString(String.valueOf(text.charAt(i)), 12 + i * step + random.nextInt(6), 44 + random.nextInt(14));
            }
            for (int i = 0; i < 2; i++) {
                g.setColor(new Color(60 + random.nextInt(80), 60 + random.nextInt(80), 60 + random.nextInt(80)));
                g.setStroke(new BasicStroke(1.5f));
                int y = 20 + random.nextInt(30);
                g.drawLine(0, y, W, y + random.nextInt(21) - 10);
            }
            for (int i = 0; i < 300; i++) {
                img.setRGB(random.nextInt(W), random.nextInt(H), random.nextInt(0xFFFFFF));
            }
        } finally {
            g.dispose();
        }
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(img, "png", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
