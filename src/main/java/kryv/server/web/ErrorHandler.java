package kryv.server.web;

import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Turns every failure into a code. Details go to the log, without the message, which can have input. */
@RestControllerAdvice
class ErrorHandler {
    private static final Logger LOG = LoggerFactory.getLogger(ErrorHandler.class);

    @ExceptionHandler
    ResponseEntity<Map<String, Object>> refusal(ApiException error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error.code());
        body.putAll(error.details());
        ResponseEntity.BodyBuilder response = ResponseEntity.status(error.status());
        if (error.status() == HttpStatus.TOO_MANY_REQUESTS) {
            response.header("Retry-After", String.valueOf(error.details().get("seconds")));
        }
        return response.body(body);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Map<String, Object>> unreadable() {
        return refusal(ApiException.invalid());
    }

    @ExceptionHandler
    ResponseEntity<Map<String, Object>> other(Exception error) {
        if (error instanceof ErrorResponse response) {
            HttpStatusCode status = response.getStatusCode();
            String code = status.value() == 404 ? "not_found" : "invalid";
            if (status.is4xxClientError()) {
                return ResponseEntity.status(status).body(Map.of("error", code));
            }
        }
        LOG.error("Unexpected {} at {}", error.getClass().getName(), origin(error));
        return ResponseEntity.internalServerError().body(Map.of("error", "internal"));
    }

    private static String origin(Throwable error) {
        for (StackTraceElement element : error.getStackTrace()) {
            if (element.getClassName().startsWith("kryv.server")) {
                return element.toString();
            }
        }
        return "an unknown place";
    }
}
