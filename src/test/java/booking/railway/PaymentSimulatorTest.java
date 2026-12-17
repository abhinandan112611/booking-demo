package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import booking.railway.PaymentSimulator.Decision;
import booking.railway.PaymentSimulator.Result;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

/** The simulated bank: every published test value gives its fixed outcome; anything else is refused. */
class PaymentSimulatorTest {

    @ParameterizedTest
    @CsvSource({
        "success@addspay, SUCCESS, , false",
        "SLOW@addspay, SUCCESS, , true",
        "nofunds@addspay, DECLINED, INSUFFICIENT_FUNDS, false",
        "declined@addspay, DECLINED, BANK_DECLINED, false",
        "' timeout@addspay ', TIMEOUT, BANK_TIMEOUT, false"})
    void upiTestIds(String id, Result result, String code, boolean slow) {
        Decision d = PaymentSimulator.decide("upi", id, null, null, null);
        assertEquals(PaymentSimulator.Method.UPI, d.method());
        assertEquals(result, d.result());
        assertEquals(code, d.failureCode());
        assertEquals(slow, d.slow());
        assertFalse(d.otpRequired());
        assertEquals(id.trim().toLowerCase(), d.instrument());
    }

    @ParameterizedTest
    @CsvSource({
        "4111 1111 1111 1111, SUCCESS, , 1111",
        "4000-0000-0000-0077, SUCCESS, , 0077",
        "4000000000009995, DECLINED, INSUFFICIENT_FUNDS, 9995",
        "4000000000000002, DECLINED, BANK_DECLINED, 0002",
        "4000000000000119, TIMEOUT, BANK_TIMEOUT, 0119"})
    void testCards(String number, Result result, String code, String last4) {
        Decision d = PaymentSimulator.decide("CARD", null, number, null, null);
        assertEquals(result, d.result());
        assertEquals(code, d.failureCode());
        assertTrue(d.otpRequired(), "cards always ask the OTP");
        assertEquals("Card **** " + last4, d.instrument(), "only the last 4 digits are kept");
    }

    @ParameterizedTest
    @CsvSource({"APPROVE, SUCCESS", "insufficient, DECLINED", "DECLINE, DECLINED", "NO_RESPONSE, TIMEOUT"})
    void netBankingButtons(String action, Result result) {
        Decision d = PaymentSimulator.decide("NETBANKING", null, null, "adb", action);
        assertEquals(result, d.result());
        assertEquals("ADDS Demo Bank", d.instrument());
        assertFalse(d.otpRequired());
    }

    @Test
    void realLookingValuesAreRefused() {
        assertEquals("TEST_INSTRUMENT_REQUIRED", assertThrows(ApiException.class,
                () -> PaymentSimulator.decide("UPI", "someone@okbank", null, null, null)).code());
        assertEquals("TEST_INSTRUMENT_REQUIRED", assertThrows(ApiException.class,
                () -> PaymentSimulator.decide("CARD", null, "5500 0000 0000 0004", null, null)).code());
        assertEquals("TEST_INSTRUMENT_REQUIRED", assertThrows(ApiException.class,
                () -> PaymentSimulator.decide("CARD", null, null, null, null)).code());
        assertEquals(400, assertThrows(ApiException.class,
                () -> PaymentSimulator.decide("UPI", "", null, null, null)).status());
    }

    @Test
    void badMethodBankOrAction() {
        assertEquals("METHOD_INVALID", assertThrows(ApiException.class,
                () -> PaymentSimulator.decide("WALLET", null, null, null, null)).code());
        assertEquals("BANK_INVALID", assertThrows(ApiException.class,
                () -> PaymentSimulator.decide("NETBANKING", null, null, "SBI", "APPROVE")).code());
        assertEquals("BANK_ACTION_INVALID", assertThrows(ApiException.class,
                () -> PaymentSimulator.decide("NETBANKING", null, null, "NWB", null)).code());
    }

    @Test
    void everyPublishedTestValueIsAccepted() {
        for (PaymentSimulator.TestValue v : PaymentSimulator.testValues()) {
            Decision d = v.method().equals("UPI")
                    ? PaymentSimulator.decide("UPI", v.value(), null, null, null)
                    : PaymentSimulator.decide("CARD", null, v.value(), null, null);
            assertEquals(v.outcome(), d.result() == Result.SUCCESS ? "SUCCESS" : d.failureCode(), v.value());
        }
    }
}
