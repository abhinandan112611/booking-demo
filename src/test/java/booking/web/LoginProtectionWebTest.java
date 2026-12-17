package booking.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import booking.railway.ApiException;
import booking.railway.IpAddresses;
import booking.railway.LoginProtectionService;
import booking.railway.LoginProtectionSettings;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

/** Client IP selection (X-Forwarded-For only when configured) and the JSON error format with Retry-After. No DB. */
class LoginProtectionWebTest {

    private static MockHttpServletRequest req(String remote, String xff) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/auth/login");
        r.setRemoteAddr(remote);
        if (xff != null) {
            r.addHeader("X-Forwarded-For", xff);
        }
        return r;
    }

    @Test
    void forwardedForIsIgnoredByDefault() {
        ClientIp ip = new ClientIp(LoginProtectionSettings.defaults());
        assertEquals("127.0.0.1", ip.of(req("127.0.0.1", "203.0.113.9")));
        assertEquals("0:0:0:0:0:0:0:1", ip.of(req("0:0:0:0:0:0:0:1", null)));
    }

    @Test
    void demoSimulatedIpTakesTheFirstEntryAndTrustedProxyTheLast() {
        LoginProtectionSettings.Builder demo = LoginProtectionSettings.builder();
        demo.demoAllowSimulatedIp = true;
        assertEquals("203.0.113.9", new ClientIp(demo.build()).of(req("127.0.0.1", "203.0.113.9, 198.51.100.1")));
        LoginProtectionSettings.Builder proxy = LoginProtectionSettings.builder();
        proxy.trustProxy = true;
        assertEquals("198.51.100.1", new ClientIp(proxy.build()).of(req("10.0.0.5", "203.0.113.9, 198.51.100.1")));
        // Not an IP literal: ignored, the connection address is used (and no DNS lookup is made).
        assertEquals("10.0.0.5", new ClientIp(proxy.build()).of(req("10.0.0.5", "evil.example")));
        assertEquals("10.0.0.5", new ClientIp(proxy.build()).of(req("10.0.0.5", "203.0.113.0/24")));
    }

    @Test
    void ipLiteralsOnly() {
        assertEquals("192.0.2.1", IpAddresses.normalize(" 192.0.2.1 "));
        assertEquals("2001:db8:0:0:0:0:0:1", IpAddresses.normalize("[2001:db8::1]"));
        assertNull(IpAddresses.normalize("localhost"));
        assertNull(IpAddresses.normalize("1.2.3"));
        assertNull(IpAddresses.normalize("256.1.1.1"));
        assertNull(IpAddresses.normalize("fe80::1%eth0"));
        assertTrue(IpAddresses.isLoopback("127.0.0.2"));
        assertTrue(IpAddresses.isLoopback("::1"));
        assertFalse(IpAddresses.isLoopback("192.0.2.1"));
    }

    @Test
    void errorBodyHasTheCommonFieldsAndRetryAfter() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("code", "TOO_SOON");
        d.put("retry_after_seconds", 4);
        d.put("captcha_required", true);
        ResponseEntity<Map<String, Object>> r = new GlobalExceptionHandler()
                .api(new ApiException(429, "TOO_SOON", "Please wait 4 seconds before trying again.", d));
        assertEquals(429, r.getStatusCode().value());
        assertEquals("4", r.getHeaders().getFirst("Retry-After"));
        Map<String, Object> b = r.getBody();
        assertEquals("TOO_SOON", b.get("code"));
        assertEquals("TOO_SOON", b.get("error"));
        assertEquals(4, b.get("retry_after_seconds"));
        assertEquals(true, b.get("captcha_required"));
        assertEquals("Please wait 4 seconds before trying again.", b.get("message"));

        d.put("retry_after_seconds", null);
        ResponseEntity<Map<String, Object>> noWait = new GlobalExceptionHandler().api(new ApiException(400, "CAPTCHA_REQUIRED", "x", d));
        assertNull(noWait.getHeaders().getFirst("Retry-After"));
        assertTrue(noWait.getBody().containsKey("retry_after_seconds"));
        // Other API errors are unchanged: no extra fields, no header.
        ResponseEntity<Map<String, Object>> old = new GlobalExceptionHandler().api(ApiException.conflict("EMAIL_TAKEN", "An account with this email already exists."));
        assertEquals(4, old.getBody().size());
        assertNull(old.getHeaders().getFirst("Retry-After"));
    }

    /** The login page has a text for every code the server can send (js/adds-auth.js PROTECTION_TEXT). */
    @Test
    void pageKnowsEveryProtectionCode() throws Exception {
        String js = Files.readString(Path.of("src/main/resources/static/js/adds-auth.js"), StandardCharsets.UTF_8);
        for (String code : new String[] {LoginProtectionService.ACCOUNT_LOCKED, LoginProtectionService.IP_BLOCKED,
                LoginProtectionService.RATE_LIMITED, LoginProtectionService.TOO_SOON, LoginProtectionService.CAPTCHA_REQUIRED,
                LoginProtectionService.CAPTCHA_INVALID, LoginProtectionService.INVALID_CREDENTIALS}) {
            assertTrue(js.contains("    " + code + ": '"), "adds-auth.js PROTECTION_TEXT has " + code);
        }
        String login = Files.readString(Path.of("src/main/resources/static/login.html"), StandardCharsets.UTF_8);
        assertTrue(login.contains("/api/auth/captcha") && login.contains("captchaId") && login.contains("captchaAnswer"));
    }
}
