package booking.railway;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Server-side validation of a reservation request (Master Prompt 7.1, 7.2, 8.4, 10 layer 1). Pure: no
 * database, no clock. It returns a list of error strings "field: CODE" (empty list = valid) so the
 * controller can answer 400 before taking a connection or a lock. Limits come from config_rules.
 *
 * <ul>
 *   <li>class must be offered (EC is not); quota GENERAL or TATKAL; 1A has no Tatkal</li>
 *   <li>1 .. general.max_passengers (6) or tatkal.max_passengers (4) passengers</li>
 *   <li>name 1-60 characters, letters and single spaces only (trimmed first)</li>
 *   <li>age 1-120; gender M, F or T</li>
 *   <li>berth preference empty/NONE, or a berth type that exists in the class layout (Section 6.3)</li>
 *   <li>at least one adult (age &gt;= 12)</li>
 *   <li>no duplicate passenger (same name ignoring case and spacing, same age, same gender)</li>
 * </ul>
 * The per-user monthly ticket limit and the Tatkal Aadhaar requirement are separate pure checks because
 * they need facts (tickets booked this month, aadhaar flag) that the caller reads.
 */
public final class BookingValidator {

    /** One passenger as submitted. Null fields are reported as REQUIRED. */
    public record Passenger(String name, Integer age, String gender, String berthPreference) {
    }

    /** One chosen berth (coach number + berth number), for passenger i at position i (Step 12a). */
    public record SeatChoice(String coach, Integer berth) {
    }

    /** Coach numbers as the generator writes them (S1, B3, A1, H1, M1...). */
    private static final Pattern COACH = Pattern.compile("[A-Z]{1,2}[0-9]{1,2}");
    public static final int MAX_BERTH_NO = 200;

    public static final int ADULT_AGE = 12;
    public static final int MIN_AGE = 1;
    public static final int MAX_AGE = 120;
    public static final int MAX_NAME_LENGTH = 60;

    private static final Pattern NAME = Pattern.compile("[A-Za-z]+( [A-Za-z]+)*");
    private static final Set<String> GENDERS = Set.of("M", "F", "T");

    /** Berth types per class, as in the generator's layouts (Section 6.3). */
    private static final Map<String, Set<String>> BERTH_TYPES = Map.of(
            "SL", Set.of("LB", "MB", "UB", "SL", "SU"),
            "3A", Set.of("LB", "MB", "UB", "SL", "SU"),
            "3E", Set.of("LB", "MB", "UB", "SL", "SU"),
            "2A", Set.of("LB", "UB", "SL", "SU"),
            "1A", Set.of("LB", "UB"),
            "CC", Set.of("WS", "MS", "AS"),
            "2S", Set.of("WS", "MS", "AS"));

    private final RuleConfig rules;

    public BookingValidator(RuleConfig rules) {
        if (rules == null) {
            throw new IllegalArgumentException("rules must not be null");
        }
        this.rules = rules;
    }

    /** Validates class, quota and passenger list. Empty result = valid. */
    public List<String> validate(String classCode, String quotaText, List<Passenger> passengers) {
        List<String> errors = new ArrayList<>();

        boolean classOk = classCode != null && RailClasses.ALL.contains(classCode);
        if (!classOk) {
            errors.add("classCode: INVALID");
        }
        Quota quota = null;
        try {
            quota = Quota.parse(quotaText);
        } catch (IllegalArgumentException e) {
            errors.add("quota: INVALID");
        }
        if (classOk && quota != null && !RailClasses.offered(classCode, quota)) {
            errors.add("classCode: NOT_OFFERED_FOR_QUOTA");
        }

        if (passengers == null || passengers.isEmpty()) {
            errors.add("passengers: REQUIRED");
            return errors;
        }
        if (quota != null) {
            int max = rules.integer(quota == Quota.TATKAL ? "tatkal.max_passengers" : "general.max_passengers");
            if (passengers.size() > max) {
                errors.add("passengers: TOO_MANY");
                return errors;
            }
        }

        boolean anyAdult = false;
        boolean allAgesKnown = true;
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < passengers.size(); i++) {
            String f = "passengers[" + i + "]";
            Passenger p = passengers.get(i);
            if (p == null) {
                errors.add(f + ": REQUIRED");
                allAgesKnown = false;
                continue;
            }

            String name = p.name() == null ? null : p.name().trim();
            boolean nameOk = false;
            if (name == null || name.isEmpty()) {
                errors.add(f + ".name: REQUIRED");
            } else if (name.length() > MAX_NAME_LENGTH) {
                errors.add(f + ".name: TOO_LONG");
            } else if (!NAME.matcher(name).matches()) {
                errors.add(f + ".name: INVALID");
            } else {
                nameOk = true;
            }

            Integer age = p.age();
            boolean ageOk = false;
            if (age == null) {
                errors.add(f + ".age: REQUIRED");
                allAgesKnown = false;
            } else if (age < MIN_AGE || age > MAX_AGE) {
                errors.add(f + ".age: OUT_OF_RANGE");
            } else {
                ageOk = true;
                if (age >= ADULT_AGE) {
                    anyAdult = true;
                }
            }

            String gender = p.gender();
            boolean genderOk = gender != null && GENDERS.contains(gender);
            if (gender == null) {
                errors.add(f + ".gender: REQUIRED");
            } else if (!genderOk) {
                errors.add(f + ".gender: INVALID");
            }

            String pref = p.berthPreference();
            if (pref != null && !pref.isEmpty() && !"NONE".equals(pref) && classOk
                    && !BERTH_TYPES.get(classCode).contains(pref)) {
                errors.add(f + ".berthPreference: INVALID");
            }

            if (nameOk && ageOk && genderOk) {
                String key = name.toLowerCase(Locale.ROOT) + "|" + age + "|" + gender;
                if (!seen.add(key)) {
                    errors.add(f + ": DUPLICATE");
                }
            }
        }
        if (allAgesKnown && !anyAdult) {
            errors.add("passengers: NO_ADULT");
        }
        return errors;
    }

    /**
     * Shape check of chosen berths (Step 12a). Null = auto-assign (no seat errors). Otherwise exactly one
     * berth per passenger, each coach/berth well formed, no berth chosen twice. Whether the berth exists on
     * this run/class/quota (400) and is free (409) is decided against the database by the caller.
     */
    public List<String> validateSeats(List<SeatChoice> seats, int passengerCount) {
        List<String> errors = new ArrayList<>();
        if (seats == null) {
            return errors;
        }
        if (seats.size() != passengerCount) {
            errors.add("seats: COUNT_MISMATCH");
        }
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < seats.size(); i++) {
            String f = "seats[" + i + "]";
            SeatChoice s = seats.get(i);
            if (s == null) {
                errors.add(f + ": REQUIRED");
                continue;
            }
            boolean coachOk = s.coach() != null && COACH.matcher(s.coach()).matches();
            boolean berthOk = s.berth() != null && s.berth() >= 1 && s.berth() <= MAX_BERTH_NO;
            if (!coachOk) {
                errors.add(f + ".coach: INVALID");
            }
            if (!berthOk) {
                errors.add(f + ".berth: INVALID");
            }
            if (coachOk && berthOk && !seen.add(s.coach() + "-" + s.berth())) {
                errors.add(f + ": DUPLICATE");
            }
        }
        return errors;
    }

    /**
     * Monthly limit (7.1): a user may book general.monthly_tickets tickets (reservations/PNRs) per calendar
     * month, or general.monthly_tickets_aadhaar if aadhaar_verified (simulated). True if one more is allowed.
     */
    public boolean monthlyLimitAllowsAnother(int ticketsBookedThisMonth, boolean aadhaarVerified) {
        if (ticketsBookedThisMonth < 0) {
            throw new IllegalArgumentException("ticketsBookedThisMonth must not be negative");
        }
        int limit = rules.integer(aadhaarVerified ? "general.monthly_tickets_aadhaar" : "general.monthly_tickets");
        return ticketsBookedThisMonth < limit;
    }

    /** Tatkal needs the (simulated) Aadhaar flag (7.2). Returns an error string, or null when allowed. */
    public String tatkalEligibilityError(Quota quota, boolean aadhaarVerified) {
        if (quota == null) {
            throw new IllegalArgumentException("quota is required");
        }
        return quota == Quota.TATKAL && !aadhaarVerified ? "user: TATKAL_REQUIRES_AADHAAR" : null;
    }
}
