package com.codearcheologist.exception;

import org.springframework.http.HttpStatus;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;

public class ApiException extends RuntimeException {

    private final ErrorCode errorCode;
    private final HttpStatus status;
    private final Map<String, String> fieldErrors;

    public ApiException(ErrorCode errorCode, String message) {
        this(errorCode, defaultStatus(errorCode), message, Map.of(), null);
    }

    public ApiException(ErrorCode errorCode, String message, Map<String, String> fieldErrors) {
        this(errorCode, defaultStatus(errorCode), message, fieldErrors, null);
    }

    public ApiException(ErrorCode errorCode, HttpStatus status, String message) {
        this(errorCode, status, message, Map.of(), null);
    }

    public ApiException(ErrorCode errorCode, String message, Throwable cause) {
        this(errorCode, defaultStatus(errorCode), message, Map.of(), cause);
    }

    public ApiException(
            ErrorCode errorCode,
            HttpStatus status,
            String message,
            Map<String, String> fieldErrors,
            Throwable cause
    ) {
        super(message, cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.fieldErrors = fieldErrors == null || fieldErrors.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(Map.copyOf(fieldErrors));
    }

    private static HttpStatus defaultStatus(ErrorCode errorCode) {
        return Objects.requireNonNull(errorCode, "errorCode must not be null").getDefaultStatus();
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public Map<String, String> getFieldErrors() {
        return fieldErrors;
    }
}
