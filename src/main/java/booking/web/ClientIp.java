package booking.web;

import booking.railway.IpAddresses;
import booking.railway.LoginProtectionSettings;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

/**
 * The caller's IP for the login protections. Default: the real connection address (getRemoteAddr()).
 * X-Forwarded-For is read only when configured:
 * <ul>
 *   <li>TRUST_PROXY=true (app behind one trusted reverse proxy): the LAST entry, the one that proxy added;</li>
 *   <li>DEMO_ALLOW_SIMULATED_IP=true (demo scripts only, never in production): the FIRST entry, so a script can
 *       pretend to be another client.</li>
 * </ul>
 * Anything that is not a plain IP literal is ignored (no DNS lookups).
 */
@Component
public class ClientIp {

    private final LoginProtectionSettings settings;

    public ClientIp(LoginProtectionSettings settings) {
        this.settings = settings;
    }

    public String of(HttpServletRequest req) {
        if (settings.demoAllowSimulatedIp() || settings.trustProxy()) {
            String xff = req.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                String[] parts = xff.split(",");
                String pick = settings.demoAllowSimulatedIp() ? parts[0] : parts[parts.length - 1];
                String n = IpAddresses.normalize(pick);
                if (n != null) {
                    return n;
                }
            }
        }
        String remote = IpAddresses.normalize(req.getRemoteAddr());
        return remote != null ? remote : "0.0.0.0";
    }
}
