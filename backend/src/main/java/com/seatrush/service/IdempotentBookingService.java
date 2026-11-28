package com.seatrush.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.seatrush.dto.BookingRequest;
import com.seatrush.dto.BookingResponse;
import com.seatrush.dto.ErrorResponse;
import com.seatrush.dto.IdempotencyResult;
import com.seatrush.exception.AppException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

@Service
public class IdempotentBookingService {

    private final IdempotencyService idempotencyService;
    private final BookingService bookingService;
    private final ObjectMapper objectMapper;

    public IdempotentBookingService(
            IdempotencyService idempotencyService,
            BookingService bookingService,
            ObjectMapper objectMapper
    ) {
        this.idempotencyService = idempotencyService;
        this.bookingService = bookingService;
        this.objectMapper = objectMapper;
    }

    public static String computeRequestHash(BookingRequest request) {
        String raw = request.journeyId() + ":" + request.fromStopIndex() + ":" + request.toStopIndex();
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 algorithm not available", e);
        }
    }

    /**
     * Idempotently books a seat.
     *
     * Comment on step 4: the booking and its stored response must commit atomically;
     * a crash between them would let a retry create a second booking.
     *
     * Comment: the Redis in-flight lock from SPEC section 8 is added in B05 on top of this.
     */
    public IdempotencyResult book(Long userId, String key, BookingRequest request) {
        String requestHash = computeRequestHash(request);

        // 1 & 2. Claim or inspect existing key
        IdempotencyService.ClaimResult claimResult = idempotencyService.claim(userId, key, requestHash);
        if (claimResult instanceof IdempotencyService.ClaimResult.Replayed replayed) {
            BookingResponse booking = null;
            if (replayed.statusCode() == 201) {
                try {
                    booking = objectMapper.readValue(replayed.body(), BookingResponse.class);
                } catch (Exception ignored) {}
            }
            return new IdempotencyResult(replayed.statusCode(), replayed.body(), true, booking);
        }

        // 3. On a new claim, run the booking logic.
        // 4. On success (201), response_status=201 and response_body are written inside BookingAttemptService.tryAllocate.
        try {
            BookingResponse response = bookingService.book(userId, key, request);
            String responseBody;
            try {
                responseBody = objectMapper.writeValueAsString(response);
            } catch (JsonProcessingException e) {
                throw new RuntimeException("Failed to serialize BookingResponse", e);
            }
            return new IdempotencyResult(201, responseBody, false, response);
        } catch (AppException ex) {
            if (ex.getStatus().is4xxClientError()) {
                // For deterministic 4xx outcomes (400, 404, 409 SOLD_OUT, 409 overlap) store the response in its own short transaction
                try {
                    ErrorResponse err = new ErrorResponse(ex.getCode(), ex.getMessage(), Instant.now());
                    String errJson = objectMapper.writeValueAsString(err);
                    idempotencyService.complete(userId, key, ex.getStatus().value(), errJson);
                } catch (JsonProcessingException ignored) {}
                throw ex;
            } else {
                // For 5xx/503 outcomes DELETE the claim row so a retry can run again
                idempotencyService.delete(userId, key);
                throw ex;
            }
        } catch (RuntimeException ex) {
            // For 5xx/unexpected outcomes DELETE the claim row so a retry can run again
            idempotencyService.delete(userId, key);
            throw ex;
        } catch (Exception ex) {
            idempotencyService.delete(userId, key);
            throw new RuntimeException("Unexpected error during booking", ex);
        }
    }
}
