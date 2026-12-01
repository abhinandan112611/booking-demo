package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import booking.railway.BookingValidator.Passenger;
import org.junit.jupiter.api.Test;

/** Passenger and request validation (Section 8.4), monthly limit and Tatkal Aadhaar check (no database). */
class BookingValidatorTest {

    private final BookingValidator v = new BookingValidator(TestRules.config());

    private static Passenger p(String name, Integer age, String gender, String pref) {
        return new Passenger(name, age, gender, pref);
    }

    private static Passenger adult(String name) {
        return p(name, 30, "F", null);
    }

    private static List<Passenger> list(Passenger... ps) {
        return Arrays.asList(ps);
    }

    private static List<Passenger> adults(int n) {
        List<Passenger> out = new ArrayList<>();
        String[] names = {"Asha Rao", "Ravi Kumar", "Meena Iyer", "John Dsouza", "Farah Khan", "Kiran Patil", "Leela Nair"};
        for (int i = 0; i < n; i++) {
            out.add(adult(names[i]));
        }
        return out;
    }

    @Test
    void validRequestHasNoErrors() {
        List<String> e = v.validate("SL", "GENERAL", list(
                p("Asha Rao", 34, "F", "LB"), p("Ravi Kumar", 8, "M", "NONE"), p("Sam", 61, "T", "")));
        assertEquals(Collections.emptyList(), e);
    }

    @Test
    void classAndQuotaChecked() {
        assertTrue(v.validate("EC", "GENERAL", adults(1)).contains("classCode: INVALID"));
        assertTrue(v.validate(null, "GENERAL", adults(1)).contains("classCode: INVALID"));
        assertTrue(v.validate("SL", "LADIES", adults(1)).contains("quota: INVALID"));
        assertTrue(v.validate("SL", "general", adults(1)).contains("quota: INVALID"));
        assertEquals(List.of("classCode: NOT_OFFERED_FOR_QUOTA"), v.validate("1A", "TATKAL", adults(1)));
        assertEquals(Collections.emptyList(), v.validate("1A", "GENERAL", adults(1)));
    }

    @Test
    void passengerCountLimitsPerQuota() {
        assertEquals(List.of("passengers: REQUIRED"), v.validate("SL", "GENERAL", List.of()));
        assertEquals(List.of("passengers: REQUIRED"), v.validate("SL", "GENERAL", null));
        assertEquals(Collections.emptyList(), v.validate("SL", "GENERAL", adults(6)));
        assertEquals(List.of("passengers: TOO_MANY"), v.validate("SL", "GENERAL", adults(7)));
        assertEquals(Collections.emptyList(), v.validate("3A", "TATKAL", adults(4)));
        assertEquals(List.of("passengers: TOO_MANY"), v.validate("3A", "TATKAL", adults(5)));
    }

    @Test
    void nameRules() {
        assertEquals(List.of("passengers[0].name: REQUIRED"), v.validate("SL", "GENERAL", list(p(null, 30, "F", null))));
        assertEquals(List.of("passengers[0].name: REQUIRED"), v.validate("SL", "GENERAL", list(p("   ", 30, "F", null))));
        assertEquals(List.of("passengers[0].name: INVALID"), v.validate("SL", "GENERAL", list(p("R2D2", 30, "F", null))));
        assertEquals(List.of("passengers[0].name: INVALID"), v.validate("SL", "GENERAL", list(p("O'Brien", 30, "F", null))));
        assertEquals(List.of("passengers[0].name: INVALID"), v.validate("SL", "GENERAL", list(p("Asha  Rao", 30, "F", null))));
        assertEquals(List.of("passengers[0].name: INVALID"),
                v.validate("SL", "GENERAL", list(p("Robert'); DROP TABLE users;--", 30, "F", null))));
        String sixty = "A".repeat(60);
        assertEquals(Collections.emptyList(), v.validate("SL", "GENERAL", list(p(sixty, 30, "F", null))));
        assertEquals(List.of("passengers[0].name: TOO_LONG"), v.validate("SL", "GENERAL", list(p(sixty + "B", 30, "F", null))));
        assertEquals(Collections.emptyList(), v.validate("SL", "GENERAL", list(p("  Asha Rao  ", 30, "F", null))));
    }

    @Test
    void ageBoundaries() {
        assertEquals(Collections.emptyList(), v.validate("SL", "GENERAL", list(adult("Asha Rao"), p("Baby", 1, "M", null))));
        assertEquals(Collections.emptyList(), v.validate("SL", "GENERAL", list(p("Old Timer", 120, "M", null))));
        assertTrue(v.validate("SL", "GENERAL", list(adult("Asha Rao"), p("Baby", 0, "M", null))).contains("passengers[1].age: OUT_OF_RANGE"));
        assertTrue(v.validate("SL", "GENERAL", list(p("Too Old", 121, "M", null))).contains("passengers[0].age: OUT_OF_RANGE"));
        assertEquals(List.of("passengers[0].age: REQUIRED"), v.validate("SL", "GENERAL", list(p("Asha Rao", null, "F", null))));
    }

    @Test
    void genderRules() {
        assertEquals(List.of("passengers[0].gender: INVALID"), v.validate("SL", "GENERAL", list(p("Asha Rao", 30, "X", null))));
        assertEquals(List.of("passengers[0].gender: INVALID"), v.validate("SL", "GENERAL", list(p("Asha Rao", 30, "f", null))));
        assertEquals(List.of("passengers[0].gender: REQUIRED"), v.validate("SL", "GENERAL", list(p("Asha Rao", 30, null, null))));
    }

    @Test
    void atLeastOneAdult() {
        assertEquals(List.of("passengers: NO_ADULT"),
                v.validate("SL", "GENERAL", list(p("Kid One", 11, "M", null), p("Kid Two", 9, "F", null))));
        assertEquals(Collections.emptyList(),
                v.validate("SL", "GENERAL", list(p("Teen", 12, "M", null), p("Kid Two", 9, "F", null))));
    }

    @Test
    void duplicatePassengerRejectedIgnoringCaseAndOuterSpaces() {
        assertEquals(List.of("passengers[1]: DUPLICATE"),
                v.validate("SL", "GENERAL", list(p("Asha Rao", 30, "F", null), p(" asha RAO ", 30, "F", "UB"))));
        // Same name, different age or gender: allowed.
        assertEquals(Collections.emptyList(),
                v.validate("SL", "GENERAL", list(p("Asha Rao", 30, "F", null), p("Asha Rao", 31, "F", null))));
        assertEquals(Collections.emptyList(),
                v.validate("SL", "GENERAL", list(p("Sam Lee", 30, "F", null), p("Sam Lee", 30, "M", null))));
    }

    @Test
    void berthPreferenceMustExistInTheClassLayout() {
        assertEquals(Collections.emptyList(), v.validate("SL", "GENERAL", list(p("Asha Rao", 30, "F", "SU"))));
        assertEquals(List.of("passengers[0].berthPreference: INVALID"), v.validate("2A", "GENERAL", list(p("Asha Rao", 30, "F", "MB"))));
        assertEquals(List.of("passengers[0].berthPreference: INVALID"), v.validate("1A", "GENERAL", list(p("Asha Rao", 30, "F", "SL"))));
        assertEquals(Collections.emptyList(), v.validate("CC", "GENERAL", list(p("Asha Rao", 30, "F", "WS"))));
        assertEquals(List.of("passengers[0].berthPreference: INVALID"), v.validate("2S", "GENERAL", list(p("Asha Rao", 30, "F", "LB"))));
        assertEquals(List.of("passengers[0].berthPreference: INVALID"), v.validate("SL", "GENERAL", list(p("Asha Rao", 30, "F", "lb"))));
    }

    @Test
    void severalErrorsReportedTogether() {
        List<String> e = v.validate("SL", "GENERAL", list(p("", 0, "Q", "XX"), null));
        assertEquals(List.of("passengers[0].name: REQUIRED", "passengers[0].age: OUT_OF_RANGE",
                "passengers[0].gender: INVALID", "passengers[0].berthPreference: INVALID", "passengers[1]: REQUIRED"), e);
    }

    @Test
    void monthlyLimitSixOrTwelveWithAadhaar() {
        assertTrue(v.monthlyLimitAllowsAnother(5, false));
        assertFalse(v.monthlyLimitAllowsAnother(6, false));
        assertTrue(v.monthlyLimitAllowsAnother(11, true));
        assertFalse(v.monthlyLimitAllowsAnother(12, true));
        assertThrows(IllegalArgumentException.class, () -> v.monthlyLimitAllowsAnother(-1, true));
    }

    @Test
    void tatkalNeedsAadhaarFlag() {
        assertEquals("user: TATKAL_REQUIRES_AADHAAR", v.tatkalEligibilityError(Quota.TATKAL, false));
        assertNull(v.tatkalEligibilityError(Quota.TATKAL, true));
        assertNull(v.tatkalEligibilityError(Quota.GENERAL, false));
    }

    @Test
    void limitsComeFromConfig() {
        BookingValidator three = new BookingValidator(TestRules.with("tatkal.max_passengers", "3"));
        assertEquals(List.of("passengers: TOO_MANY"), three.validate("3A", "TATKAL", adults(4)));
        BookingValidator missing = new BookingValidator(TestRules.with("general.max_passengers", null));
        assertThrows(IllegalStateException.class, () -> missing.validate("SL", "GENERAL", adults(1)));
    }

    // ---- Step 12a: chosen berths (shape only; existence and freeness are checked against the database)

    private static BookingValidator.SeatChoice seat(String coach, Integer berth) {
        return new BookingValidator.SeatChoice(coach, berth);
    }

    @Test
    void noSeatsMeansAutoAssignAndNoErrors() {
        assertEquals(List.of(), v.validateSeats(null, 3));
    }

    @Test
    void oneValidSeatPerPassengerIsAccepted() {
        assertEquals(List.of(), v.validateSeats(List.of(seat("S1", 1), seat("S6", 72), seat("A1", 48)), 3));
    }

    @Test
    void seatCountMustMatchPassengerCount() {
        assertEquals(List.of("seats: COUNT_MISMATCH"), v.validateSeats(List.of(seat("S1", 1)), 2));
        assertEquals(List.of("seats: COUNT_MISMATCH"), v.validateSeats(List.of(seat("S1", 1), seat("S1", 2)), 1));
        assertEquals(List.of("seats: COUNT_MISMATCH"), v.validateSeats(List.of(), 1));
    }

    @Test
    void malformedCoachOrBerthIsRejected() {
        assertEquals(List.of("seats[0].coach: INVALID"), v.validateSeats(List.of(seat("s1", 1)), 1));
        assertEquals(List.of("seats[0].coach: INVALID"), v.validateSeats(List.of(seat("S1'; --", 1)), 1));
        assertEquals(List.of("seats[0].coach: INVALID"), v.validateSeats(List.of(seat(null, 1)), 1));
        assertEquals(List.of("seats[0].berth: INVALID"), v.validateSeats(List.of(seat("S1", 0)), 1));
        assertEquals(List.of("seats[0].berth: INVALID"), v.validateSeats(List.of(seat("S1", 201)), 1));
        assertEquals(List.of("seats[0].berth: INVALID"), v.validateSeats(List.of(seat("S1", null)), 1));
        assertEquals(List.of("seats[0]: REQUIRED"), v.validateSeats(Arrays.asList((BookingValidator.SeatChoice) null), 1));
    }

    @Test
    void sameBerthTwiceIsADuplicate() {
        assertEquals(List.of("seats[1]: DUPLICATE"), v.validateSeats(List.of(seat("B2", 7), seat("B2", 7)), 2));
        assertEquals(List.of(), v.validateSeats(List.of(seat("B2", 7), seat("B3", 7)), 2));
    }
}
