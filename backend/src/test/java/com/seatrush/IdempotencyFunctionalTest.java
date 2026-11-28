package com.seatrush;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.seatrush.dto.BookingRequest;
import com.seatrush.dto.BookingResponse;
import com.seatrush.dto.ErrorResponse;
import com.seatrush.entity.BookingStatus;
import com.seatrush.service.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.ActiveProfiles;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class IdempotencyFunctionalTest {

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private ObjectMapper objectMapper;

    private Long journeyId;
    private Long trainId;
    private final List<Long> stationIds = new ArrayList<>();
    private final List<Long> seatIds = new ArrayList<>();
    private Long user1Id;
    private Long user2Id;
    private String user1Token;
    private String user2Token;

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("DELETE FROM idempotency_keys");
        jdbcTemplate.update("DELETE FROM seat_allocations");
        jdbcTemplate.update("DELETE FROM bookings");
        jdbcTemplate.update("DELETE FROM journeys");
        jdbcTemplate.update("DELETE FROM seats");
        jdbcTemplate.update("DELETE FROM train_stops");
        jdbcTemplate.update("DELETE FROM trains");
        jdbcTemplate.update("DELETE FROM stations");
        jdbcTemplate.update("DELETE FROM users");

        stationIds.clear();
        seatIds.clear();

        for (int i = 0; i < 6; i++) {
            KeyHolder kh = new GeneratedKeyHolder();
            final int idx = i;
            jdbcTemplate.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO stations (code, name, city) VALUES (?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS
                );
                ps.setString(1, "ST" + idx);
                ps.setString(2, "Station-" + idx);
                ps.setString(3, "City-" + idx);
                return ps;
            }, kh);
            stationIds.add(extractId(kh));
        }

        KeyHolder trainKh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO trains (number, name) VALUES ('TR101', 'Test Express')",
                Statement.RETURN_GENERATED_KEYS
            );
            return ps;
        }, trainKh);
        trainId = extractId(trainKh);

        for (int i = 0; i < 6; i++) {
            jdbcTemplate.update(
                "INSERT INTO train_stops (train_id, stop_index, station_id, arrival_offset_min, departure_offset_min, distance_km) " +
                "VALUES (?, ?, ?, ?, ?, ?)",
                trainId, i, stationIds.get(i), i * 30, i * 30 + 5, i * 50
            );
        }

        for (int i = 1; i <= 2; i++) {
            KeyHolder seatKh = new GeneratedKeyHolder();
            final int seatNo = i;
            jdbcTemplate.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO seats (train_id, coach, seat_no, seat_type) VALUES (?, 'C1', ?, 'STANDARD')",
                    Statement.RETURN_GENERATED_KEYS
                );
                ps.setLong(1, trainId);
                ps.setInt(2, seatNo);
                return ps;
            }, seatKh);
            seatIds.add(extractId(seatKh));
        }

        KeyHolder journeyKh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO journeys (train_id, travel_date, booking_opens_at, status) " +
                "VALUES (?, CURRENT_DATE(), ?, 'OPEN')",
                Statement.RETURN_GENERATED_KEYS
            );
            ps.setLong(1, trainId);
            ps.setTimestamp(2, java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusHours(1)));
            return ps;
        }, journeyKh);
        journeyId = extractId(journeyKh);

        KeyHolder u1Kh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO users (name, email, password_hash, role) VALUES ('User 1', 'u1@example.com', 'hash', 'USER')",
                Statement.RETURN_GENERATED_KEYS
            );
            return ps;
        }, u1Kh);
        user1Id = extractId(u1Kh);

        KeyHolder u2Kh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO users (name, email, password_hash, role) VALUES ('User 2', 'u2@example.com', 'hash', 'USER')",
                Statement.RETURN_GENERATED_KEYS
            );
            return ps;
        }, u2Kh);
        user2Id = extractId(u2Kh);

        user1Token = jwtService.generateToken(user1Id, "USER");
        user2Token = jwtService.generateToken(user2Id, "USER");
    }

    private long extractId(KeyHolder keyHolder) {
        if (!keyHolder.getKeyList().isEmpty()) {
            java.util.Map<String, Object> keys = keyHolder.getKeyList().get(0);
            for (java.util.Map.Entry<String, Object> entry : keys.entrySet()) {
                if ("id".equalsIgnoreCase(entry.getKey()) && entry.getValue() instanceof Number n) {
                    return n.longValue();
                }
            }
        }
        Number key = keyHolder.getKey();
        if (key != null) {
            return key.longValue();
        }
        throw new IllegalStateException("Failed to extract generated ID");
    }

    private HttpHeaders createHeaders(String token, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return headers;
    }

    @Test
    void missingHeader_returns400() {
        HttpEntity<BookingRequest> entity = new HttpEntity<>(
            new BookingRequest(journeyId, 0, 2),
            createHeaders(user1Token, null)
        );
        ResponseEntity<ErrorResponse> resp = rest.postForEntity("/api/bookings", entity, ErrorResponse.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().code()).isEqualTo("INVALID_IDEMPOTENCY_KEY");
    }

    @Test
    void blankOrTooLongHeader_returns400() {
        HttpEntity<BookingRequest> blankEntity = new HttpEntity<>(
            new BookingRequest(journeyId, 0, 2),
            createHeaders(user1Token, "   ")
        );
        ResponseEntity<ErrorResponse> blankResp = rest.postForEntity("/api/bookings", blankEntity, ErrorResponse.class);
        assertThat(blankResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(blankResp.getBody().code()).isEqualTo("INVALID_IDEMPOTENCY_KEY");

        HttpEntity<BookingRequest> longEntity = new HttpEntity<>(
            new BookingRequest(journeyId, 0, 2),
            createHeaders(user1Token, "k".repeat(65))
        );
        ResponseEntity<ErrorResponse> longResp = rest.postForEntity("/api/bookings", longEntity, ErrorResponse.class);
        assertThat(longResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(longResp.getBody().code()).isEqualTo("INVALID_IDEMPOTENCY_KEY");
    }

    @Test
    void sameKeySamePayloadTwice_identicalStatusAndBody_exactlyOneBookingRow() {
        String key = "idem-test-key-1";
        HttpEntity<BookingRequest> entity = new HttpEntity<>(
            new BookingRequest(journeyId, 0, 2),
            createHeaders(user1Token, key)
        );

        // First call
        ResponseEntity<String> resp1 = rest.postForEntity("/api/bookings", entity, String.class);
        assertThat(resp1.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(resp1.getHeaders().getContentType()).isNotNull();
        assertThat(resp1.getHeaders().getContentType().includes(MediaType.APPLICATION_JSON)).isTrue();

        // Second call (replay)
        ResponseEntity<String> resp2 = rest.postForEntity("/api/bookings", entity, String.class);
        assertThat(resp2.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(resp2.getBody()).isEqualTo(resp1.getBody());

        // Check exactly one booking row in database
        Integer count = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM bookings WHERE user_id = ?",
            Integer.class,
            user1Id
        );
        assertThat(count).isEqualTo(1);
    }

    @Test
    void sameKeyDifferentPayload_returns422() {
        String key = "idem-test-key-conflict";
        HttpEntity<BookingRequest> entity1 = new HttpEntity<>(
            new BookingRequest(journeyId, 0, 2),
            createHeaders(user1Token, key)
        );
        ResponseEntity<BookingResponse> resp1 = rest.postForEntity("/api/bookings", entity1, BookingResponse.class);
        assertThat(resp1.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // Same key, different stop range -> 422
        HttpEntity<BookingRequest> entity2 = new HttpEntity<>(
            new BookingRequest(journeyId, 0, 3),
            createHeaders(user1Token, key)
        );
        ResponseEntity<ErrorResponse> resp2 = rest.postForEntity("/api/bookings", entity2, ErrorResponse.class);
        assertThat(resp2.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(resp2.getBody()).isNotNull();
        assertThat(resp2.getBody().code()).isEqualTo("IDEMPOTENCY_CONFLICT");
    }

    @Test
    void twoDifferentUsers_sameKeyString_bothSucceed() {
        String sharedKey = "shared-idem-key";

        // User 1 books stop 0 -> 2
        HttpEntity<BookingRequest> req1 = new HttpEntity<>(
            new BookingRequest(journeyId, 0, 2),
            createHeaders(user1Token, sharedKey)
        );
        ResponseEntity<BookingResponse> resp1 = rest.postForEntity("/api/bookings", req1, BookingResponse.class);
        assertThat(resp1.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // User 2 books stop 2 -> 4 with the SAME key string
        HttpEntity<BookingRequest> req2 = new HttpEntity<>(
            new BookingRequest(journeyId, 2, 4),
            createHeaders(user2Token, sharedKey)
        );
        ResponseEntity<BookingResponse> resp2 = rest.postForEntity("/api/bookings", req2, BookingResponse.class);
        assertThat(resp2.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // Both bookings exist
        Integer totalBookings = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM bookings WHERE journey_id = ?",
            Integer.class,
            journeyId
        );
        assertThat(totalBookings).isEqualTo(2);
    }

    @Test
    void storedBody_equalsFirstResponse() {
        String key = "idem-test-key-stored-body";
        HttpEntity<BookingRequest> entity = new HttpEntity<>(
            new BookingRequest(journeyId, 1, 3),
            createHeaders(user1Token, key)
        );
        ResponseEntity<String> resp1 = rest.postForEntity("/api/bookings", entity, String.class);
        assertThat(resp1.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        String storedBody = jdbcTemplate.queryForObject(
            "SELECT response_body FROM idempotency_keys WHERE user_id = ? AND idem_key = ?",
            String.class,
            user1Id, key
        );
        assertThat(storedBody).isEqualTo(resp1.getBody());

        Integer storedStatus = jdbcTemplate.queryForObject(
            "SELECT response_status FROM idempotency_keys WHERE user_id = ? AND idem_key = ?",
            Integer.class,
            user1Id, key
        );
        assertThat(storedStatus).isEqualTo(201);
    }
}
