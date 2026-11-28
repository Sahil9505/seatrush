package com.seatrush.controller;

import com.seatrush.dto.BookingRequest;
import com.seatrush.dto.IdempotencyResult;
import com.seatrush.exception.InvalidIdempotencyKeyException;
import com.seatrush.service.IdempotentBookingService;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/bookings")
public class BookingController {

    private final IdempotentBookingService idempotentBookingService;

    public BookingController(IdempotentBookingService idempotentBookingService) {
        this.idempotentBookingService = idempotentBookingService;
    }

    @PostMapping
    @PreAuthorize("hasRole('USER')")
    public ResponseEntity<String> createBooking(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody BookingRequest request,
            Authentication authentication
    ) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 64) {
            throw new InvalidIdempotencyKeyException("Idempotency-Key header is required, non-blank, and at most 64 characters");
        }

        // userId from the JWT only
        Long userId = Long.valueOf(authentication.getName());
        IdempotencyResult result = idempotentBookingService.book(userId, idempotencyKey, request);
        return ResponseEntity.status(result.statusCode())
                .contentType(MediaType.APPLICATION_JSON)
                .body(result.body());
    }
}
