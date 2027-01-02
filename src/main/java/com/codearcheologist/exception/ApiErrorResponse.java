package com.codearcheologist.exception;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.Map;

public record ApiErrorResponse(
        Instant timestamp,
        int status,
        String code,
        String message,
        String path,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        Map<String, String> fieldErrors
) {
    public static ApiErrorResponse of(
            int status,
            ErrorCode code,
            String message,
            String path,
            Map<String, String> fieldErrors
    ) {
        return new ApiErrorResponse(
                Instant.now(),
                status,
                code.name(),
                message,
                path,
                fieldErrors == null || fieldErrors.isEmpty() ? null : Map.copyOf(fieldErrors)
        );
    }
}
