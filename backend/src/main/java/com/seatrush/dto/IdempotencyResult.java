package com.seatrush.dto;

public record IdempotencyResult(
    int statusCode,
    String body,
    boolean replayed,
    BookingResponse bookingResponse
) {}
