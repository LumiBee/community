package com.lumibee.hive.exception;

import org.springframework.http.HttpStatus;

public class BizException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public BizException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status != null ? status : HttpStatus.BAD_REQUEST;
        this.code = code != null ? code : this.status.name();
    }

    public BizException(HttpStatus status, String message) {
        this(status, status != null ? status.name() : "BAD_REQUEST", message);
    }

    public static BizException badRequest(String message) {
        return new BizException(HttpStatus.BAD_REQUEST, "BAD_REQUEST", message);
    }

    public static BizException unauthorized(String message) {
        return new BizException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", message);
    }

    public static BizException forbidden(String message) {
        return new BizException(HttpStatus.FORBIDDEN, "FORBIDDEN", message);
    }

    public static BizException notFound(String message) {
        return new BizException(HttpStatus.NOT_FOUND, "NOT_FOUND", message);
    }

    public static BizException conflict(String message) {
        return new BizException(HttpStatus.CONFLICT, "CONFLICT", message);
    }

    public static BizException tooManyRequests(String message) {
        return new BizException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", message);
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }
}
