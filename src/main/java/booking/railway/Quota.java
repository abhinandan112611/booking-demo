package booking.railway;

/** The only two reservation quotas ADDS supports (Master Prompt Section 2). */
public enum Quota {
    GENERAL,
    TATKAL;

    /** Parses "GENERAL" / "TATKAL" exactly (as stored in slots.quota); anything else is rejected. */
    public static Quota parse(String s) {
        if ("GENERAL".equals(s)) {
            return GENERAL;
        }
        if ("TATKAL".equals(s)) {
            return TATKAL;
        }
        throw new IllegalArgumentException("unknown quota: " + s);
    }
}
