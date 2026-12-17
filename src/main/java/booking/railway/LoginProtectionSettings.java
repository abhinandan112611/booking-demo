package booking.railway;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Every login-protection limit (application.properties, prefix adds.login; each one has an environment override,
 * e.g. LOCKOUT_MAX_FAILURES). Defaults below are the ones in force when nothing is set.
 */
@ConfigurationProperties(prefix = "adds.login")
public record LoginProtectionSettings(
        // 1. Account lockout
        int lockoutMaxFailures,
        int lockoutWindowMinutes,
        int lockoutDurationMinutes,
        // 2. IP rate limiting
        int ipMaxRequestsPerMinute,
        int registerMaxPerHour,
        int ipMaxFailures,
        int ipFailureWindowMinutes,
        int ipBlockDurationMinutes,
        // 3. Progressive delay
        int backoffStartAfterFailures,
        int backoffBaseSeconds,
        int backoffMaxSeconds,
        // 4. CAPTCHA
        int captchaAfterFailures,
        int captchaTtlSeconds,
        int captchaLength,
        int captchaMaxPerIpPerMinute,
        String captchaProvider,
        // 5. Automatic IP blocklist
        int sprayingEmailThreshold,
        int sprayingWindowMinutes,
        int velocityThreshold,
        int velocityWindowSeconds,
        int autoBlockDurationHours,
        boolean autoBlockExemptLoopback,
        // Client IP
        boolean trustProxy,
        boolean demoAllowSimulatedIp) {

    public static LoginProtectionSettings defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        Builder b = new Builder();
        b.lockoutMaxFailures = lockoutMaxFailures;
        b.lockoutWindowMinutes = lockoutWindowMinutes;
        b.lockoutDurationMinutes = lockoutDurationMinutes;
        b.ipMaxRequestsPerMinute = ipMaxRequestsPerMinute;
        b.registerMaxPerHour = registerMaxPerHour;
        b.ipMaxFailures = ipMaxFailures;
        b.ipFailureWindowMinutes = ipFailureWindowMinutes;
        b.ipBlockDurationMinutes = ipBlockDurationMinutes;
        b.backoffStartAfterFailures = backoffStartAfterFailures;
        b.backoffBaseSeconds = backoffBaseSeconds;
        b.backoffMaxSeconds = backoffMaxSeconds;
        b.captchaAfterFailures = captchaAfterFailures;
        b.captchaTtlSeconds = captchaTtlSeconds;
        b.captchaLength = captchaLength;
        b.captchaMaxPerIpPerMinute = captchaMaxPerIpPerMinute;
        b.captchaProvider = captchaProvider;
        b.sprayingEmailThreshold = sprayingEmailThreshold;
        b.sprayingWindowMinutes = sprayingWindowMinutes;
        b.velocityThreshold = velocityThreshold;
        b.velocityWindowSeconds = velocityWindowSeconds;
        b.autoBlockDurationHours = autoBlockDurationHours;
        b.autoBlockExemptLoopback = autoBlockExemptLoopback;
        b.trustProxy = trustProxy;
        b.demoAllowSimulatedIp = demoAllowSimulatedIp;
        return b;
    }

    /** Mutable copy used by tests (and by defaults()). Field defaults = the documented defaults. */
    public static final class Builder {
        public int lockoutMaxFailures = 5;
        public int lockoutWindowMinutes = 30;
        public int lockoutDurationMinutes = 30;
        public int ipMaxRequestsPerMinute = 20;
        public int registerMaxPerHour = 20;
        public int ipMaxFailures = 10;
        public int ipFailureWindowMinutes = 5;
        public int ipBlockDurationMinutes = 30;
        public int backoffStartAfterFailures = 2;
        public int backoffBaseSeconds = 1;
        public int backoffMaxSeconds = 60;
        public int captchaAfterFailures = 3;
        public int captchaTtlSeconds = 300;
        public int captchaLength = 5;
        public int captchaMaxPerIpPerMinute = 10;
        public String captchaProvider = "image";
        public int sprayingEmailThreshold = 3;
        public int sprayingWindowMinutes = 5;
        public int velocityThreshold = 9;
        public int velocityWindowSeconds = 60;
        public int autoBlockDurationHours = 24;
        public boolean autoBlockExemptLoopback = true;
        public boolean trustProxy = false;
        public boolean demoAllowSimulatedIp = false;

        public LoginProtectionSettings build() {
            return new LoginProtectionSettings(lockoutMaxFailures, lockoutWindowMinutes, lockoutDurationMinutes,
                    ipMaxRequestsPerMinute, registerMaxPerHour, ipMaxFailures, ipFailureWindowMinutes,
                    ipBlockDurationMinutes, backoffStartAfterFailures, backoffBaseSeconds, backoffMaxSeconds,
                    captchaAfterFailures, captchaTtlSeconds, captchaLength, captchaMaxPerIpPerMinute, captchaProvider,
                    sprayingEmailThreshold, sprayingWindowMinutes, velocityThreshold, velocityWindowSeconds,
                    autoBlockDurationHours, autoBlockExemptLoopback, trustProxy, demoAllowSimulatedIp);
        }
    }

    /** Seconds an email+IP pair must wait after n consecutive failures: 0 below the start, then base x 2^k, capped. */
    public int backoffSeconds(int consecutiveFailures) {
        if (consecutiveFailures < backoffStartAfterFailures) {
            return 0;
        }
        int exponent = Math.min(consecutiveFailures - backoffStartAfterFailures, 30);
        long wait = (long) backoffBaseSeconds << exponent;
        return (int) Math.min(wait, backoffMaxSeconds);
    }
}
