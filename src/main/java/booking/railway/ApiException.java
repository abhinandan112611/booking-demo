package booking.railway;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A business failure with a fixed HTTP status and a stable error code (Master Prompt 9.4 mapping):
 * 400 validation, 401 unauthenticated, 403 not allowed, 404 not found, 409 conflict, 503 busy.
 * Thrown by the railway services; turned into JSON by booking.web.GlobalExceptionHandler.
 */
public class ApiException extends RuntimeException {

    private final int status;
    private final String code;
    private final Map<String, Object> details;

    public ApiException(int status, String code, String message) {
        this(status, code, message, Map.of());
    }

    public ApiException(int status, String code, String message, Map<String, Object> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = Collections.unmodifiableMap(new LinkedHashMap<>(details));
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> details() {
        return details;
    }

    public static ApiException badRequest(String code, String message) {
        return new ApiException(400, code, message);
    }

    public static ApiException unauthorized() {
        return new ApiException(401, "UNAUTHENTICATED", "Please log in.");
    }

    /** The single login failure answer: same body for unknown email, wrong/empty password, NULL hash. */
    public static ApiException unauthorizedLogin() {
        return new ApiException(401, "LOGIN_FAILED", "Email or password is wrong.");
    }

    public static ApiException forbidden(String code, String message) {
        return new ApiException(403, code, message);
    }

    public static ApiException notFound(String what) {
        return new ApiException(404, "NOT_FOUND", what + " not found.");
    }

    public static ApiException conflict(String code, String message) {
        return new ApiException(409, code, message);
    }

    public static ApiException busy() {
        return new ApiException(503, "BUSY", "The system is busy. Please try again.");
    }
}
