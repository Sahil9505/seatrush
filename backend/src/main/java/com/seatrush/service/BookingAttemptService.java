package com.seatrush.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.seatrush.dto.BookingResponse;
import com.seatrush.entity.BookingStatus;
import com.seatrush.exception.ConflictingBookingException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Map;

@Service
public class BookingAttemptService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String PNR_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public BookingAttemptService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    private String generatePnr() {
        StringBuilder sb = new StringBuilder(10);
        for (int i = 0; i < 10; i++) {
            sb.append(PNR_CHARS.charAt(RANDOM.nextInt(PNR_CHARS.length())));
        }
        return sb.toString();
    }

    /**
     * Overload for direct callers without idempotency key.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public BookingResponse tryAllocate(
            long journeyId,
            long userId,
            int fromStopIndex,
            int toStopIndex,
            long seatId,
            String coach,
            int seatNo,
            BigDecimal price
    ) {
        return tryAllocate(journeyId, userId, null, fromStopIndex, toStopIndex, seatId, coach, seatNo, price);
    }

    /**
     * Executes in ONE new isolated transaction.
     * Inserts the booking (HELD, hold_expires_at via TIMESTAMPADD(MINUTE, 10, NOW()) in SQL),
     * then inserts the seat_allocations rows in ASCENDING segment_index order.
     *
     * Note on step 4: the booking and its stored response must commit atomically;
     * a crash between them would let a retry create a second booking.
     *
     * Note: the Redis in-flight lock from SPEC section 8 is added in B05 on top of this.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public BookingResponse tryAllocate(
            long journeyId,
            long userId,
            String idemKey,
            int fromStopIndex,
            int toStopIndex,
            long seatId,
            String coach,
            int seatNo,
            BigDecimal price
    ) {
        // Lock order rule: user row first, then booking and allocation rows, always (D15).
        // Acquire exclusive per-user lock to serialize bookings per user and prevent concurrent overlap race conditions.
        jdbcTemplate.queryForObject("SELECT id FROM users WHERE id = ? FOR UPDATE", Long.class, userId);

        // Authoritative overlap check inside the user-locked transaction:
        // Check for active CONFIRMED or non-expired HELD bookings overlapping this journey and range
        Integer activeOverlaps = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM bookings " +
            "WHERE user_id = ? AND journey_id = ? " +
            "  AND (status = 'CONFIRMED' OR (status = 'HELD' AND (hold_expires_at IS NULL OR hold_expires_at > NOW()))) " +
            "  AND from_stop_index < ? AND to_stop_index > ?",
            Integer.class,
            userId, journeyId, toStopIndex, fromStopIndex
        );
        if (activeOverlaps != null && activeOverlaps > 0) {
            throw new ConflictingBookingException("User already has an overlapping active booking on this journey");
        }

        String pnr = generatePnr();
        KeyHolder keyHolder = new GeneratedKeyHolder();

        String insertBookingSql =
            "INSERT INTO bookings (pnr, user_id, journey_id, from_stop_index, to_stop_index, status, seat_id, price, hold_expires_at, idempotency_key) " +
            "VALUES (?, ?, ?, ?, ?, 'HELD', ?, ?, TIMESTAMPADD(MINUTE, 10, NOW()), ?)";

        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                insertBookingSql,
                Statement.RETURN_GENERATED_KEYS
            );
            ps.setString(1, pnr);
            ps.setLong(2, userId);
            ps.setLong(3, journeyId);
            ps.setInt(4, fromStopIndex);
            ps.setInt(5, toStopIndex);
            ps.setLong(6, seatId);
            ps.setBigDecimal(7, price);
            ps.setString(8, idemKey);
            return ps;
        }, keyHolder);

        long bookingId;
        if (!keyHolder.getKeyList().isEmpty()) {
            Map<String, Object> keys = keyHolder.getKeyList().get(0);
            Number num = null;
            for (Map.Entry<String, Object> entry : keys.entrySet()) {
                if ("id".equalsIgnoreCase(entry.getKey()) && entry.getValue() instanceof Number n) {
                    num = n;
                    break;
                }
            }
            bookingId = num != null ? num.longValue() : keyHolder.getKey().longValue();
        } else {
            Number key = keyHolder.getKey();
            if (key == null) {
                throw new IllegalStateException("Failed to retrieve generated booking ID");
            }
            bookingId = key.longValue();
        }

        // Insert seat_allocations rows in strictly ASCENDING segment_index order
        for (int seg = fromStopIndex; seg < toStopIndex; seg++) {
            jdbcTemplate.update(
                "INSERT INTO seat_allocations (journey_id, seat_id, segment_index, booking_id) VALUES (?, ?, ?, ?)",
                journeyId, seatId, seg, bookingId
            );
        }

        LocalDateTime holdExpiresAt = jdbcTemplate.queryForObject(
            "SELECT hold_expires_at FROM bookings WHERE id = ?",
            (rs, rowNum) -> {
                Timestamp ts = rs.getTimestamp("hold_expires_at");
                return ts != null ? ts.toLocalDateTime() : null;
            },
            bookingId
        );

        BookingResponse response = new BookingResponse(
            bookingId,
            pnr,
            BookingStatus.HELD,
            seatId,
            coach,
            seatNo,
            holdExpiresAt,
            price
        );

        // Atomically write response_status=201 and response_body inside this same transaction
        if (idemKey != null) {
            try {
                String responseBody = objectMapper.writeValueAsString(response);
                jdbcTemplate.update(
                    "UPDATE idempotency_keys SET response_status = 201, response_body = ? WHERE user_id = ? AND idem_key = ?",
                    responseBody, userId, idemKey
                );
            } catch (JsonProcessingException e) {
                throw new RuntimeException("Failed to serialize BookingResponse for idempotency completion", e);
            }
        }

        return response;
    }
}
