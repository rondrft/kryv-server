package kryv.server.web;

import java.util.Map;
import org.springframework.http.HttpStatus;

/** A refusal that the client can understand. Its text never repeats what was sent. */
public final class ApiException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final transient Map<String, Object> details;

    public ApiException(HttpStatus status, String code) {
        this(status, code, Map.of());
    }

    public ApiException(HttpStatus status, String code, Map<String, Object> details) {
        super(code, null, false, false);
        this.status = status;
        this.code = code;
        this.details = Map.copyOf(details);
    }

    public static ApiException invalid() {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid");
    }

    public static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "not_found");
    }

    /** The same answer for every problem with a token, so that it says nothing about which one. */
    public static ApiException session() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "session");
    }

    public static ApiException limit(String what, long most) {
        return new ApiException(HttpStatus.PAYMENT_REQUIRED, "limit", Map.of("limit", what, "most", most));
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> details() {
        return details;
    }
}
