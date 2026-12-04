package com.seatrush.exception;

import org.springframework.http.HttpStatus;

public class GateUnavailableException extends AppException {
    public GateUnavailableException(String message) {
        super("GATE_UNAVAILABLE", message, HttpStatus.SERVICE_UNAVAILABLE);
    }

    public GateUnavailableException(String message, Throwable cause) {
        super("GATE_UNAVAILABLE", message, HttpStatus.SERVICE_UNAVAILABLE);
        initCause(cause);
    }
}
