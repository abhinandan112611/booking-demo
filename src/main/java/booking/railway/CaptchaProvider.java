package booking.railway;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * A CAPTCHA source, chosen by adds.login.captcha-provider (CAPTCHA_PROVIDER). The default "image" is self-hosted
 * (ImageCaptchaProvider). A hosted service such as Cloudflare Turnstile or Google reCAPTCHA can be added later as
 * another implementation: create() would return only the site key, and verifyAndConsume() would send the token to
 * the service's verify endpoint. The answer is always checked on the server only.
 */
public interface CaptchaProvider {

    /** A new challenge for the browser. image is a data: URL (null for hosted widgets). */
    record Challenge(String provider, String captchaId, String image, int expiresInSeconds) {
    }

    String name();

    Challenge create(Connection c, String clientIp) throws SQLException;

    /** True only for a right answer to an unused, unexpired challenge from the same IP. Any call uses the challenge up. */
    boolean verifyAndConsume(Connection c, String captchaId, String answer, String clientIp) throws SQLException;
}
