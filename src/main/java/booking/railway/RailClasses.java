package booking.railway;

import java.util.Set;

/**
 * Class codes offered by ADDS (Master Prompt 2.1, same list as the run_classes CHECK constraint).
 * EC is not offered. 1A is GENERAL only: Tatkal is not offered for 1A.
 */
public final class RailClasses {

    public static final Set<String> ALL = Set.of("SL", "3A", "2A", "CC", "2S", "3E", "1A");

    private RailClasses() {
    }

    /** Returns the code unchanged if ADDS offers it, otherwise throws. */
    public static String require(String classCode) {
        if (classCode == null || !ALL.contains(classCode)) {
            throw new IllegalArgumentException("class not offered in ADDS: " + classCode);
        }
        return classCode;
    }

    /** True when ADDS sells this class in this quota (everything except 1A Tatkal). */
    public static boolean offered(String classCode, Quota quota) {
        return ALL.contains(classCode) && !(quota == Quota.TATKAL && "1A".equals(classCode));
    }

    /** True for the classes listed in config_rules classes.ac. */
    public static boolean isAc(RuleConfig rules, String classCode) {
        return rules.list("classes.ac").contains(require(classCode));
    }
}
