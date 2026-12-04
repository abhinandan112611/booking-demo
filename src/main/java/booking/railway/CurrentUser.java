package booking.railway;

/** The logged-in user resolved from the session cookie. */
public record CurrentUser(int id, String name, String email, boolean aadhaarVerified) {
}
