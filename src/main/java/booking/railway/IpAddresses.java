package booking.railway;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/** IP literal checks without any DNS lookup (only strings that are already IP literals reach InetAddress). */
public final class IpAddresses {

    private static final Pattern V4 = Pattern.compile("^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    private static final Pattern V6 = Pattern.compile("^[0-9A-Fa-f:.]{2,45}$");

    private IpAddresses() {
    }

    /** The address in Java's text form, or null if s is not a plain IPv4/IPv6 literal (no host names, no zones, no masks). */
    public static String normalize(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        if (t.startsWith("[") && t.endsWith("]")) {
            t = t.substring(1, t.length() - 1);
        }
        boolean v4 = V4.matcher(t).matches();
        boolean v6 = !v4 && t.indexOf(':') >= 0 && V6.matcher(t).matches();
        if (!v4 && !v6) {
            return null;
        }
        try {
            return InetAddress.getByName(t).getHostAddress();
        } catch (UnknownHostException e) {
            return null;
        }
    }

    public static boolean isLoopback(String ip) {
        String n = normalize(ip);
        if (n == null) {
            return false;
        }
        try {
            return InetAddress.getByName(n).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
