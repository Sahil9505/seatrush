package com.seatrush.exception;

import org.springframework.http.HttpStatus;

public class InvalidIdempotencyKeyException extends AppException {
    public InvalidIdempotencyKeyException(String message) {
        super("INVALID_IDEMPOTENCY_KEY", message, HttpStatus.BAD_REQUEST);
    }
}
