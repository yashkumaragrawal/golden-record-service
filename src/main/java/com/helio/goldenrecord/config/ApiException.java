package com.helio.goldenrecord.config;

import org.springframework.http.HttpStatus;

/** An expected client error. The code must never contain field values. */
public class ApiException extends RuntimeException {
    private final HttpStatus status;

    public ApiException(HttpStatus status, String code) {
        super(code);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
