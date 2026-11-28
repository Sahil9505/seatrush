package com.seatrush.exception;

import org.springframework.http.HttpStatus;

public class IdempotencyInProgressException extends AppException {
    private final int retryAfterSeconds;

    public IdempotencyInProgressException(String message) {
        this(message, 1);
    }

    public IdempotencyInProgressException(String message, int retryAfterSeconds) {
        super("IDEMPOTENCY_IN_PROGRESS", message, HttpStatus.CONFLICT);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public int getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
