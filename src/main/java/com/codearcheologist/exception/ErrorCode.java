package com.codearcheologist.exception;

import org.springframework.http.HttpStatus;

public enum ErrorCode {

    INVALID_REPOSITORY_URL(HttpStatus.BAD_REQUEST),
    VALIDATION_ERROR(HttpStatus.BAD_REQUEST),
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND),
    REPOSITORY_NOT_FOUND(HttpStatus.NOT_FOUND),
    REPOSITORY_NOT_INDEXED(HttpStatus.CONFLICT),
    CONVERSATION_NOT_FOUND(HttpStatus.NOT_FOUND),
    FILE_NOT_FOUND(HttpStatus.NOT_FOUND),
    NODE_NOT_FOUND(HttpStatus.NOT_FOUND),
    JOB_NOT_FOUND(HttpStatus.NOT_FOUND),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED),
    NOT_ACCEPTABLE(HttpStatus.NOT_ACCEPTABLE),
    CONFLICT(HttpStatus.CONFLICT),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE),
    TOO_MANY_REQUESTS(HttpStatus.TOO_MANY_REQUESTS),
    REQUEST_ERROR(HttpStatus.BAD_REQUEST),
    GITHUB_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS),
    GITHUB_REPO_UNAVAILABLE(HttpStatus.BAD_GATEWAY),
    UPSTREAM_AI_ERROR(HttpStatus.BAD_GATEWAY),
    VECTOR_STORE_ERROR(HttpStatus.BAD_GATEWAY),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR);

    private final HttpStatus defaultStatus;

    ErrorCode(HttpStatus defaultStatus) {
        this.defaultStatus = defaultStatus;
    }

    public HttpStatus getDefaultStatus() {
        return defaultStatus;
    }
}
