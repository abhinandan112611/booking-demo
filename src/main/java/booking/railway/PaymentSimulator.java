package booking.railway;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The simulated bank behind the ADDS Pay test gateway. Pure: no database, no clock, no randomness, so a test
 * value always gives the same answer. Only the published TEST values below are accepted; anything else is
 * refused, so nobody is tempted to type a real card number, UPI ID or bank detail.
 *
 * <p>UPI and cards are decided by the test value; net banking by the button pressed on the mock bank page.
 * Cards always need the demo OTP (3-D Secure style); Tatkal needs it for every method (checked by the caller).
 */
public final class PaymentSimulator {

    public enum Method { UPI, CARD, NETBANKING }

    public enum Result { SUCCESS, DECLINED, TIMEOUT }

    /** What the simulated bank decided. {@code instrument} is masked and safe to store and show. */
    public record Decision(Method method, String instrument, Result result, String failureCode, String failureMessage,
                           boolean slow, boolean otpRequired) {
    }

    /** One published test value and what it does (served to the gateway page as its help panel). */
    public record TestValue(String method, String value, String label, String outcome) {
    }

    private record Rule(Result result, String code, boolean slow) {
    }

    private static final Map<String, Rule> UPI = new LinkedHashMap<>();
    private static final Map<String, Rule> CARDS = new LinkedHashMap<>();
    private static final Map<String, Rule> BANK_ACTIONS = new LinkedHashMap<>();
    /** Fictional banks for the net-banking list. */
    public static final Map<String, String> BANKS = new LinkedHashMap<>();

    static {
        UPI.put("success@addspay", new Rule(Result.SUCCESS, null, false));
        UPI.put("slow@addspay", new Rule(Result.SUCCESS, null, true));
        UPI.put("nofunds@addspay", new Rule(Result.DECLINED, "INSUFFICIENT_FUNDS", false));
        UPI.put("declined@addspay", new Rule(Result.DECLINED, "BANK_DECLINED", false));
        UPI.put("timeout@addspay", new Rule(Result.TIMEOUT, "BANK_TIMEOUT", false));

        CARDS.put("4111111111111111", new Rule(Result.SUCCESS, null, false));
        CARDS.put("4000000000000077", new Rule(Result.SUCCESS, null, true));
        CARDS.put("4000000000009995", new Rule(Result.DECLINED, "INSUFFICIENT_FUNDS", false));
        CARDS.put("4000000000000002", new Rule(Result.DECLINED, "BANK_DECLINED", false));
        CARDS.put("4000000000000119", new Rule(Result.TIMEOUT, "BANK_TIMEOUT", false));

        BANK_ACTIONS.put("APPROVE", new Rule(Result.SUCCESS, null, false));
        BANK_ACTIONS.put("INSUFFICIENT", new Rule(Result.DECLINED, "INSUFFICIENT_FUNDS", false));
        BANK_ACTIONS.put("DECLINE", new Rule(Result.DECLINED, "BANK_DECLINED", false));
        BANK_ACTIONS.put("NO_RESPONSE", new Rule(Result.TIMEOUT, "BANK_TIMEOUT", false));

        BANKS.put("ADB", "ADDS Demo Bank");
        BANKS.put("NWB", "Northwind Test Bank");
        BANKS.put("RVB", "Riverside Sample Bank");
    }

    private PaymentSimulator() {
    }

    public static Decision decide(String method, String upiId, String cardNumber, String bank, String bankAction) {
        Method m = parseMethod(method);
        switch (m) {
            case UPI -> {
                String id = upiId == null ? "" : upiId.trim().toLowerCase(Locale.ROOT);
                Rule r = UPI.get(id);
                if (r == null) {
                    throw notTestValue("Use one of the test UPI IDs shown (for example success@addspay).");
                }
                return decision(m, id, r, false);
            }
            case CARD -> {
                String digits = cardNumber == null ? "" : cardNumber.replaceAll("[\\s-]", "");
                Rule r = CARDS.get(digits);
                if (r == null) {
                    throw notTestValue("Use one of the test card numbers shown (for example 4111 1111 1111 1111).");
                }
                return decision(m, "Card **** " + digits.substring(12), r, true);
            }
            default -> {
                String b = bank == null ? "" : bank.trim().toUpperCase(Locale.ROOT);
                if (!BANKS.containsKey(b)) {
                    throw ApiException.badRequest("BANK_INVALID", "Choose one of the listed test banks.");
                }
                Rule r = BANK_ACTIONS.get(bankAction == null ? "" : bankAction.trim().toUpperCase(Locale.ROOT));
                if (r == null) {
                    throw ApiException.badRequest("BANK_ACTION_INVALID",
                            "bankAction must be APPROVE, INSUFFICIENT, DECLINE or NO_RESPONSE (simulated).");
                }
                return decision(m, BANKS.get(b), r, false);
            }
        }
    }

    public static Method parseMethod(String method) {
        try {
            return Method.valueOf(method == null ? "" : method.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("METHOD_INVALID", "method must be UPI, CARD or NETBANKING (simulated).");
        }
    }

    /** User-facing text for a failure code. */
    public static String message(String code) {
        return switch (code == null ? "" : code) {
            case "INSUFFICIENT_FUNDS" -> "Payment declined: insufficient balance in the test account.";
            case "BANK_DECLINED" -> "Payment declined by the bank.";
            case "BANK_TIMEOUT" -> "The bank did not respond in time.";
            case "OTP_ATTEMPTS_EXCEEDED" -> "Too many wrong OTPs. This payment was blocked.";
            case "ATTEMPTS_EXCEEDED" -> "Too many failed payment attempts for this booking.";
            default -> "Payment failed.";
        };
    }

    /** The help panel of the gateway page: every accepted test value and its outcome. */
    public static List<TestValue> testValues() {
        return List.of(
                new TestValue("UPI", "success@addspay", "Approves", "SUCCESS"),
                new TestValue("UPI", "slow@addspay", "Approves after a few seconds", "SUCCESS"),
                new TestValue("UPI", "nofunds@addspay", "Insufficient balance", "INSUFFICIENT_FUNDS"),
                new TestValue("UPI", "declined@addspay", "Bank declines", "BANK_DECLINED"),
                new TestValue("UPI", "timeout@addspay", "Bank never answers", "BANK_TIMEOUT"),
                new TestValue("CARD", "4111 1111 1111 1111", "Approves", "SUCCESS"),
                new TestValue("CARD", "4000 0000 0000 0077", "Approves after a few seconds", "SUCCESS"),
                new TestValue("CARD", "4000 0000 0000 9995", "Insufficient balance", "INSUFFICIENT_FUNDS"),
                new TestValue("CARD", "4000 0000 0000 0002", "Bank declines", "BANK_DECLINED"),
                new TestValue("CARD", "4000 0000 0000 0119", "Bank never answers", "BANK_TIMEOUT"));
    }

    private static Decision decision(Method m, String instrument, Rule r, boolean otp) {
        return new Decision(m, instrument, r.result(), r.code(), r.code() == null ? null : message(r.code()), r.slow(), otp);
    }

    private static ApiException notTestValue(String msg) {
        return ApiException.badRequest("TEST_INSTRUMENT_REQUIRED", msg + " This is a simulation: never enter real details.");
    }
}
