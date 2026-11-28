package com.seatrush.exception;

import org.springframework.http.HttpStatus;

public class IdempotencyConflictException extends AppException {
    public IdempotencyConflictException(String message) {
        super("IDEMPOTENCY_CONFLICT", message, HttpStatus.UNPROCESSABLE_ENTITY);
    }
}
