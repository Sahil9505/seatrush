package com.seatrush;

import com.seatrush.dto.BookingRequest;
import com.seatrush.dto.BookingResponse;
import com.seatrush.dto.IdempotencyResult;
import com.seatrush.exception.AppException;
import com.seatrush.exception.IdempotencyConflictException;
import com.seatrush.exception.IdempotencyInProgressException;
import com.seatrush.exception.SoldOutException;
import com.seatrush.service.IdempotentBookingService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.ActiveProfiles;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("mysqltest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IdempotencyConcurrencyTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private IdempotentBookingService idempotentBookingService;

    @BeforeAll
    void checkDatabase() {
        String currentDb = jdbcTemplate.queryForObject("SELECT DATABASE()", String.class);
        assertThat(currentDb)
            .as("Target schema must be seatrush_test to ensure test safety")
            .isEqualTo("seatrush_test");
    }

    @AfterAll
    void tearDown() {
        // Strict FK order cleanup for prefixed rows
        jdbcTemplate.update("DELETE FROM idempotency_keys WHERE user_id IN (SELECT id FROM users WHERE email LIKE 'cc-%')");
        jdbcTemplate.update("DELETE FROM seat_allocations WHERE journey_id IN (SELECT id FROM journeys WHERE train_id IN (SELECT id FROM trains WHERE number LIKE 'cc-%'))");
        jdbcTemplate.update("DELETE FROM bookings WHERE journey_id IN (SELECT id FROM journeys WHERE train_id IN (SELECT id FROM trains WHERE number LIKE 'cc-%'))");
        jdbcTemplate.update("DELETE FROM journeys WHERE train_id IN (SELECT id FROM trains WHERE number LIKE 'cc-%')");
        jdbcTemplate.update("DELETE FROM seats WHERE train_id IN (SELECT id FROM trains WHERE number LIKE 'cc-%')");
        jdbcTemplate.update("DELETE FROM train_stops WHERE train_id IN (SELECT id FROM trains WHERE number LIKE 'cc-%')");
        jdbcTemplate.update("DELETE FROM trains WHERE number LIKE 'cc-%'");
        jdbcTemplate.update("DELETE FROM stations WHERE code LIKE 'cc-%'");
        jdbcTemplate.update("DELETE FROM users WHERE email LIKE 'cc-%'");
    }

    private static class Fixture {
        final List<Long> stationIds = new ArrayList<>();
        Long trainId;
        final List<Long> seatIds = new ArrayList<>();
        Long journeyId;
        final List<Long> userIds = new ArrayList<>();
    }

    private Fixture createFixture(String roundTag, int userCount) {
        Fixture fixture = new Fixture();

        // 1. 6 stations
        for (int i = 0; i < 6; i++) {
            final int stationIdx = i;
            String code = "cc-" + roundTag.substring(0, Math.min(roundTag.length(), 4)) + stationIdx;
            KeyHolder kh = new GeneratedKeyHolder();
            String finalCode = code;
            jdbcTemplate.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO stations (code, name, city) VALUES (?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS
                );
                ps.setString(1, finalCode);
                ps.setString(2, "cc-Station-" + stationIdx);
                ps.setString(3, "cc-City-" + stationIdx);
                return ps;
            }, kh);
            fixture.stationIds.add(kh.getKey().longValue());
        }

        // 2. 1 train
        String trainNo = "cc-tr-" + roundTag;
        KeyHolder trainKh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO trains (number, name) VALUES (?, ?)",
                Statement.RETURN_GENERATED_KEYS
            );
            ps.setString(1, trainNo);
            ps.setString(2, "cc-Express-" + roundTag);
            return ps;
        }, trainKh);
        fixture.trainId = trainKh.getKey().longValue();

        // 3. 6 train stops (segments 0..4)
        for (int i = 0; i < 6; i++) {
            jdbcTemplate.update(
                "INSERT INTO train_stops (train_id, stop_index, station_id, arrival_offset_min, departure_offset_min, distance_km) " +
                "VALUES (?, ?, ?, ?, ?, ?)",
                fixture.trainId, i, fixture.stationIds.get(i), i * 30, i * 30 + 5, i * 50
            );
        }

        // 4. 10 seats
        for (int i = 1; i <= 10; i++) {
            final int seatNo = i;
            KeyHolder seatKh = new GeneratedKeyHolder();
            jdbcTemplate.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO seats (train_id, coach, seat_no, seat_type) VALUES (?, 'C1', ?, 'STANDARD')",
                    Statement.RETURN_GENERATED_KEYS
                );
                ps.setLong(1, fixture.trainId);
                ps.setInt(2, seatNo);
                return ps;
            }, seatKh);
            fixture.seatIds.add(seatKh.getKey().longValue());
        }

        // 5. 1 journey
        KeyHolder journeyKh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO journeys (train_id, travel_date, booking_opens_at, status) " +
                "VALUES (?, CURDATE(), DATE_SUB(NOW(), INTERVAL 1 HOUR), 'OPEN')",
                Statement.RETURN_GENERATED_KEYS
            );
            ps.setLong(1, fixture.trainId);
            return ps;
        }, journeyKh);
        fixture.journeyId = journeyKh.getKey().longValue();

        // 6. Users
        for (int i = 1; i <= userCount; i++) {
            final int userIdx = i;
            KeyHolder userKh = new GeneratedKeyHolder();
            jdbcTemplate.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO users (name, email, password_hash, role) VALUES (?, ?, 'cc-hash', 'USER')",
                    Statement.RETURN_GENERATED_KEYS
                );
                ps.setString(1, "cc-user-" + userIdx);
                ps.setString(2, "cc-" + roundTag + "-" + userIdx + "@test.com");
                return ps;
            }, userKh);
            fixture.userIds.add(userKh.getKey().longValue());
        }

        return fixture;
    }

    private void cleanupFixture(Fixture fixture) {
        if (fixture == null) return;
        for (Long userId : fixture.userIds) {
            jdbcTemplate.update("DELETE FROM idempotency_keys WHERE user_id = ?", userId);
        }
        if (fixture.journeyId != null) {
            jdbcTemplate.update("DELETE FROM seat_allocations WHERE journey_id = ?", fixture.journeyId);
            jdbcTemplate.update("DELETE FROM bookings WHERE journey_id = ?", fixture.journeyId);
            jdbcTemplate.update("DELETE FROM journeys WHERE id = ?", fixture.journeyId);
        }
        if (fixture.trainId != null) {
            jdbcTemplate.update("DELETE FROM seats WHERE train_id = ?", fixture.trainId);
            jdbcTemplate.update("DELETE FROM train_stops WHERE train_id = ?", fixture.trainId);
            jdbcTemplate.update("DELETE FROM trains WHERE id = ?", fixture.trainId);
        }
        for (Long stationId : fixture.stationIds) {
            jdbcTemplate.update("DELETE FROM stations WHERE id = ?", stationId);
        }
        for (Long userId : fixture.userIds) {
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);
        }
    }

    @Test
    void test1_retryStorm_20threads_sameKeyAndPayload_exactly1Booking_all201HaveSameId() throws InterruptedException {
        final int threads = 20;

        for (int round = 1; round <= 5; round++) {
            String roundTag = "t1r" + round + (int) (System.currentTimeMillis() % 1000);
            Fixture fixture = createFixture(roundTag, 1);

            ExecutorService executor = Executors.newFixedThreadPool(threads);
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch doneGate = new CountDownLatch(threads);

            AtomicInteger success201Count = new AtomicInteger(0);
            AtomicInteger inProgressCount = new AtomicInteger(0);
            List<Long> bookingIds = new CopyOnWriteArrayList<>();
            List<Throwable> unexpectedExceptions = new CopyOnWriteArrayList<>();

            final long userId = fixture.userIds.get(0);
            final String idemKey = "cc-key-" + roundTag;
            final BookingRequest request = new BookingRequest(fixture.journeyId, 0, 2);

            try {
                for (int i = 0; i < threads; i++) {
                    executor.submit(() -> {
                        try {
                            startGate.await();
                            IdempotencyResult res = idempotentBookingService.book(userId, idemKey, request);
                            if (res.statusCode() == 201) {
                                success201Count.incrementAndGet();
                                if (res.bookingResponse() != null && res.bookingResponse().bookingId() != null) {
                                    bookingIds.add(res.bookingResponse().bookingId());
                                } else {
                                    unexpectedExceptions.add(new IllegalStateException("Missing booking response or bookingId"));
                                }
                            } else {
                                unexpectedExceptions.add(new IllegalStateException("Unexpected status code: " + res.statusCode()));
                            }
                        } catch (IdempotencyInProgressException e) {
                            inProgressCount.incrementAndGet();
                        } catch (Throwable t) {
                            unexpectedExceptions.add(t);
                        } finally {
                            doneGate.countDown();
                        }
                    });
                }

                startGate.countDown();
                boolean finished = doneGate.await(30, TimeUnit.SECONDS);
                assertThat(finished).as("Round " + round + " tasks must finish within timeout").isTrue();

                assertThat(unexpectedExceptions)
                    .as("Round " + round + " should have no unexpected exceptions")
                    .isEmpty();

                // Exactly 1 booking in database
                Integer bookingCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM bookings WHERE journey_id = ?",
                    Integer.class,
                    fixture.journeyId
                );
                assertThat(bookingCount)
                    .as("Round " + round + " exactly 1 booking in DB")
                    .isEqualTo(1);

                // Every 201 has the same bookingId
                assertThat(bookingIds).isNotEmpty();
                Long firstId = bookingIds.get(0);
                assertThat(bookingIds)
                    .as("Round " + round + " all 201s must share the same bookingId")
                    .allMatch(id -> id.equals(firstId));

                // Every other outcome is IDEMPOTENCY_IN_PROGRESS or a replay of that 201
                assertThat(success201Count.get() + inProgressCount.get())
                    .as("Round " + round + " all threads must be 201 or in-progress")
                    .isEqualTo(threads);
            } finally {
                executor.shutdownNow();
                cleanupFixture(fixture);
            }
        }
    }

    @Test
    void test2_oneUserSameKey_20threads_alternatingPayloads_exactly1Booking_losingPayloadGets422() throws InterruptedException {
        final int threads = 20;

        for (int round = 1; round <= 5; round++) {
            String roundTag = "t2r" + round + (int) (System.currentTimeMillis() % 1000);
            Fixture fixture = createFixture(roundTag, 1);

            ExecutorService executor = Executors.newFixedThreadPool(threads);
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch doneGate = new CountDownLatch(threads);

            AtomicInteger success201Count = new AtomicInteger(0);
            AtomicInteger conflict422Count = new AtomicInteger(0);
            AtomicInteger inProgressCount = new AtomicInteger(0);
            List<Throwable> unexpectedExceptions = new CopyOnWriteArrayList<>();

            final long userId = fixture.userIds.get(0);
            final String idemKey = "cc-key-alt-" + roundTag;
            final BookingRequest payloadA = new BookingRequest(fixture.journeyId, 0, 2);
            final BookingRequest payloadB = new BookingRequest(fixture.journeyId, 0, 3);

            try {
                for (int i = 0; i < threads; i++) {
                    final BookingRequest request = (i % 2 == 0) ? payloadA : payloadB;
                    executor.submit(() -> {
                        try {
                            startGate.await();
                            IdempotencyResult res = idempotentBookingService.book(userId, idemKey, request);
                            if (res.statusCode() == 201) {
                                success201Count.incrementAndGet();
                            } else {
                                unexpectedExceptions.add(new IllegalStateException("Unexpected status: " + res.statusCode()));
                            }
                        } catch (IdempotencyConflictException e) {
                            conflict422Count.incrementAndGet();
                        } catch (IdempotencyInProgressException e) {
                            inProgressCount.incrementAndGet();
                        } catch (Throwable t) {
                            unexpectedExceptions.add(t);
                        } finally {
                            doneGate.countDown();
                        }
                    });
                }

                startGate.countDown();
                boolean finished = doneGate.await(30, TimeUnit.SECONDS);
                assertThat(finished).as("Round " + round + " tasks must finish within timeout").isTrue();

                assertThat(unexpectedExceptions)
                    .as("Round " + round + " should have no unexpected exceptions")
                    .isEmpty();

                // Exactly 1 booking in database
                Integer bookingCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM bookings WHERE journey_id = ?",
                    Integer.class,
                    fixture.journeyId
                );
                assertThat(bookingCount)
                    .as("Round " + round + " exactly 1 booking in DB")
                    .isEqualTo(1);

                // Winning payload got at least one 201
                assertThat(success201Count.get()).isGreaterThanOrEqualTo(1);

                // The losing payload gets 422
                assertThat(conflict422Count.get())
                    .as("Round " + round + " losing payload threads must receive 422 conflict")
                    .isGreaterThan(0);
            } finally {
                executor.shutdownNow();
                cleanupFixture(fixture);
            }
        }
    }

    @Test
    void test3_100users_3requestsEachConcurrently_10seatJourney_exactly10Held_noUserHasMoreThanOne_zeroDoubleAllocations() throws InterruptedException {
        final int userCount = 100;
        final int requestsPerUser = 3;
        final int totalThreads = userCount * requestsPerUser;

        for (int round = 1; round <= 5; round++) {
            String roundTag = "t3r" + round + (int) (System.currentTimeMillis() % 1000);
            Fixture fixture = createFixture(roundTag, userCount);

            ExecutorService executor = Executors.newFixedThreadPool(totalThreads);
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch doneGate = new CountDownLatch(totalThreads);

            ConcurrentHashMap<Long, List<Long>> userBookings = new ConcurrentHashMap<>();
            AtomicInteger soldOutCount = new AtomicInteger(0);
            AtomicInteger inProgressCount = new AtomicInteger(0);
            List<Throwable> unexpectedExceptions = new CopyOnWriteArrayList<>();

            final BookingRequest wholeRouteRequest = new BookingRequest(fixture.journeyId, 0, 5);

            try {
                for (int u = 0; u < userCount; u++) {
                    final long userId = fixture.userIds.get(u);
                    final String idemKey = "cc-key-" + roundTag + "-u" + userId;

                    for (int r = 0; r < requestsPerUser; r++) {
                        executor.submit(() -> {
                            try {
                                startGate.await();
                                IdempotencyResult res = idempotentBookingService.book(userId, idemKey, wholeRouteRequest);
                                if (res.statusCode() == 201) {
                                    if (res.bookingResponse() != null) {
                                        userBookings.computeIfAbsent(userId, k -> new CopyOnWriteArrayList<>())
                                            .add(res.bookingResponse().bookingId());
                                    }
                                } else if (res.statusCode() == 409) {
                                    soldOutCount.incrementAndGet();
                                } else {
                                    unexpectedExceptions.add(new IllegalStateException("Unexpected status: " + res.statusCode()));
                                }
                            } catch (SoldOutException e) {
                                soldOutCount.incrementAndGet();
                            } catch (IdempotencyInProgressException e) {
                                inProgressCount.incrementAndGet();
                            } catch (AppException e) {
                                if ("SOLD_OUT".equals(e.getCode())) {
                                    soldOutCount.incrementAndGet();
                                } else {
                                    unexpectedExceptions.add(e);
                                }
                            } catch (Throwable t) {
                                unexpectedExceptions.add(t);
                            } finally {
                                doneGate.countDown();
                            }
                        });
                    }
                }

                startGate.countDown();
                boolean finished = doneGate.await(60, TimeUnit.SECONDS);
                assertThat(finished).as("Round " + round + " tasks must finish within timeout").isTrue();

                assertThat(unexpectedExceptions)
                    .as("Round " + round + " should have no unexpected exceptions")
                    .isEmpty();

                // Exactly 10 HELD bookings in database
                Integer totalHeld = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM bookings WHERE journey_id = ? AND status = 'HELD'",
                    Integer.class,
                    fixture.journeyId
                );
                assertThat(totalHeld)
                    .as("Round " + round + " exactly 10 HELD bookings expected")
                    .isEqualTo(10);

                // Exactly 10 distinct users have bookings
                assertThat(userBookings.keySet())
                    .as("Round " + round + " exactly 10 users must obtain a booking")
                    .hasSize(10);

                // No user has more than 1 booking
                for (Long userId : userBookings.keySet()) {
                    List<Long> ids = userBookings.get(userId);
                    assertThat(ids).isNotEmpty();
                    Long firstBookingId = ids.get(0);
                    assertThat(ids)
                        .as("User " + userId + " must not have different bookings")
                        .allMatch(id -> id.equals(firstBookingId));
                }

                // Zero double-allocated seat-segments
                Integer duplicates = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM (SELECT segment_index, seat_id FROM seat_allocations WHERE journey_id = ? GROUP BY segment_index, seat_id HAVING COUNT(*) > 1) t",
                    Integer.class,
                    fixture.journeyId
                );
                assertThat(duplicates)
                    .as("Round " + round + " zero double-allocated seat segments")
                    .isEqualTo(0);

                // Exactly 50 seat_allocations rows (10 bookings * 5 segments)
                Integer totalAllocations = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM seat_allocations WHERE journey_id = ?",
                    Integer.class,
                    fixture.journeyId
                );
                assertThat(totalAllocations)
                    .as("Round " + round + " exactly 50 allocation rows expected")
                    .isEqualTo(50);
            } finally {
                executor.shutdownNow();
                cleanupFixture(fixture);
            }
        }
    }
}
