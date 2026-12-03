package com.seatrush;

import com.seatrush.dto.BookingRequest;
import com.seatrush.dto.BookingResponse;
import com.seatrush.dto.IdempotencyResult;
import com.seatrush.entity.BookingStatus;
import com.seatrush.exception.AppException;
import com.seatrush.exception.ConflictingBookingException;
import com.seatrush.exception.LockTimeoutException;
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
class UserBookingSerializationConcurrencyTest {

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

    /**
     * Test 1: One user, 20 threads, 20 DIFFERENT keys, same whole-route request, 10 seats
     * -> exactly 1 booking, the other 19 get 409 conflict, seats left 9.
     */
    @Test
    void test1_oneUser_20threads_differentKeys_wholeRoute_exactly1Booking_19Conflict409_seatsLeft9() throws InterruptedException {
        final int threads = 20;

        for (int round = 1; round <= 5; round++) {
            String roundTag = "u1r" + round + (int) (System.currentTimeMillis() % 1000);
            Fixture fixture = createFixture(roundTag, 1);

            ExecutorService executor = Executors.newFixedThreadPool(threads);
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch doneGate = new CountDownLatch(threads);

            AtomicInteger success201Count = new AtomicInteger(0);
            AtomicInteger conflict409Count = new AtomicInteger(0);
            List<Throwable> unexpectedExceptions = new CopyOnWriteArrayList<>();

            final long userId = fixture.userIds.get(0);
            final BookingRequest request = new BookingRequest(fixture.journeyId, 0, 5);

            try {
                for (int i = 0; i < threads; i++) {
                    final String idemKey = "cc-key-u1-" + roundTag + "-" + i;
                    executor.submit(() -> {
                        try {
                            startGate.await();
                            IdempotencyResult res = idempotentBookingService.book(userId, idemKey, request);
                            if (res.statusCode() == 201) {
                                success201Count.incrementAndGet();
                            } else if (res.statusCode() == 409) {
                                conflict409Count.incrementAndGet();
                            } else {
                                unexpectedExceptions.add(new IllegalStateException("Unexpected status code: " + res.statusCode()));
                            }
                        } catch (ConflictingBookingException e) {
                            conflict409Count.incrementAndGet();
                        } catch (AppException e) {
                            if (e.getStatus().value() == 409 && "CONFLICTING_BOOKING".equals(e.getCode())) {
                                conflict409Count.incrementAndGet();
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

                assertThat(success201Count.get())
                    .as("Round " + round + " exactly 1 success 201")
                    .isEqualTo(1);

                assertThat(conflict409Count.get())
                    .as("Round " + round + " exactly 19 threads get 409 conflict")
                    .isEqualTo(19);

                // Exactly 1 seat allocated across 5 segments (0..4)
                Integer allocatedSeatsCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(DISTINCT seat_id) FROM seat_allocations WHERE journey_id = ?",
                    Integer.class,
                    fixture.journeyId
                );
                assertThat(allocatedSeatsCount)
                    .as("Round " + round + " exactly 1 seat allocated")
                    .isEqualTo(1);

                // Seats left 9 (10 total seats - 1 allocated)
                Integer freeSeatsCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM seats WHERE train_id = ? AND id NOT IN (SELECT DISTINCT seat_id FROM seat_allocations WHERE journey_id = ?)",
                    Integer.class,
                    fixture.trainId,
                    fixture.journeyId
                );
                assertThat(freeSeatsCount)
                    .as("Round " + round + " seats left 9")
                    .isEqualTo(9);

            } finally {
                executor.shutdownNow();
                cleanupFixture(fixture);
            }
        }
    }

    /**
     * Test 2: One user, 5 threads with 5 non-overlapping ranges (0-1, 1-2, 2-3, 3-4, 4-5),
     * different keys -> all 5 succeed (no false conflicts).
     */
    @Test
    void test2_oneUser_5threads_nonOverlappingRanges_differentKeys_all5Succeed() throws InterruptedException {
        final int threads = 5;
        final int[][] ranges = {{0, 1}, {1, 2}, {2, 3}, {3, 4}, {4, 5}};

        for (int round = 1; round <= 5; round++) {
            String roundTag = "u2r" + round + (int) (System.currentTimeMillis() % 1000);
            Fixture fixture = createFixture(roundTag, 1);

            ExecutorService executor = Executors.newFixedThreadPool(threads);
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch doneGate = new CountDownLatch(threads);

            AtomicInteger success201Count = new AtomicInteger(0);
            AtomicInteger conflictCount = new AtomicInteger(0);
            List<Throwable> unexpectedExceptions = new CopyOnWriteArrayList<>();

            final long userId = fixture.userIds.get(0);

            try {
                for (int i = 0; i < threads; i++) {
                    final int threadIdx = i;
                    final String idemKey = "cc-key-nonoverlap-" + roundTag + "-" + threadIdx;
                    final BookingRequest request = new BookingRequest(fixture.journeyId, ranges[threadIdx][0], ranges[threadIdx][1]);

                    executor.submit(() -> {
                        try {
                            startGate.await();
                            IdempotencyResult res = idempotentBookingService.book(userId, idemKey, request);
                            if (res.statusCode() == 201) {
                                success201Count.incrementAndGet();
                            } else {
                                unexpectedExceptions.add(new IllegalStateException("Unexpected status code: " + res.statusCode()));
                            }
                        } catch (ConflictingBookingException e) {
                            conflictCount.incrementAndGet();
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

                assertThat(conflictCount.get())
                    .as("Round " + round + " zero false conflicts expected")
                    .isEqualTo(0);

                assertThat(success201Count.get())
                    .as("Round " + round + " all 5 threads must succeed with 201")
                    .isEqualTo(5);

                // DB verification: 5 bookings for this user, all HELD
                Integer bookingCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM bookings WHERE journey_id = ? AND user_id = ? AND status = 'HELD'",
                    Integer.class,
                    fixture.journeyId,
                    userId
                );
                assertThat(bookingCount)
                    .as("Round " + round + " exactly 5 bookings in DB for user")
                    .isEqualTo(5);

                // Exactly 5 allocations in DB across segments 0..4
                Integer allocationCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM seat_allocations WHERE journey_id = ?",
                    Integer.class,
                    fixture.journeyId
                );
                assertThat(allocationCount)
                    .as("Round " + round + " exactly 5 segment allocations")
                    .isEqualTo(5);

                // Distinct segments must be 5
                Integer distinctSegments = jdbcTemplate.queryForObject(
                    "SELECT COUNT(DISTINCT segment_index) FROM seat_allocations WHERE journey_id = ?",
                    Integer.class,
                    fixture.journeyId
                );
                assertThat(distinctSegments)
                    .as("Round " + round + " all 5 segments allocated")
                    .isEqualTo(5);

            } finally {
                executor.shutdownNow();
                cleanupFixture(fixture);
            }
        }
    }

    /**
     * Test 3: 100 users x 3 parallel requests with different keys, 10-seat journey, whole route
     * -> exactly 10 HELD, no user has more than 1, zero double-allocated seat-segments, no 503s.
     */
    @Test
    void test3_100users_3requestsEach_differentKeys_wholeRoute_exactly10Held_no503s() throws InterruptedException {
        final int userCount = 100;
        final int requestsPerUser = 3;
        final int totalRequests = userCount * requestsPerUser;

        for (int round = 1; round <= 5; round++) {
            String roundTag = "u3r" + round + (int) (System.currentTimeMillis() % 1000);
            Fixture fixture = createFixture(roundTag, userCount);

            ExecutorService executor = Executors.newFixedThreadPool(60);
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch doneGate = new CountDownLatch(totalRequests);

            AtomicInteger heldCount = new AtomicInteger(0);
            AtomicInteger conflictCount = new AtomicInteger(0);
            AtomicInteger soldOutCount = new AtomicInteger(0);
            AtomicInteger timeout503Count = new AtomicInteger(0);
            List<Throwable> unexpectedExceptions = new CopyOnWriteArrayList<>();

            final BookingRequest request = new BookingRequest(fixture.journeyId, 0, 5);

            try {
                for (int u = 0; u < userCount; u++) {
                    final long userId = fixture.userIds.get(u);
                    for (int k = 0; k < requestsPerUser; k++) {
                        final String idemKey = "cc-key-u" + u + "-k" + k + "-" + roundTag;
                        executor.submit(() -> {
                            try {
                                startGate.await();
                                IdempotencyResult res = idempotentBookingService.book(userId, idemKey, request);
                                if (res.statusCode() == 201) {
                                    heldCount.incrementAndGet();
                                } else if (res.statusCode() == 409) {
                                    conflictCount.incrementAndGet();
                                } else if (res.statusCode() == 503) {
                                    timeout503Count.incrementAndGet();
                                } else {
                                    unexpectedExceptions.add(new IllegalStateException("Unexpected status: " + res.statusCode()));
                                }
                            } catch (ConflictingBookingException e) {
                                conflictCount.incrementAndGet();
                            } catch (SoldOutException e) {
                                soldOutCount.incrementAndGet();
                            } catch (LockTimeoutException e) {
                                timeout503Count.incrementAndGet();
                            } catch (AppException e) {
                                if (e.getStatus().value() == 409) {
                                    if ("CONFLICTING_BOOKING".equals(e.getCode())) {
                                        conflictCount.incrementAndGet();
                                    } else if ("SOLD_OUT".equals(e.getCode())) {
                                        soldOutCount.incrementAndGet();
                                    } else {
                                        unexpectedExceptions.add(e);
                                    }
                                } else if (e.getStatus().value() == 503 || "LOCK_TIMEOUT".equals(e.getCode())) {
                                    timeout503Count.incrementAndGet();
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

                // No 503 lock timeouts allowed
                assertThat(timeout503Count.get())
                    .as("Round " + round + " zero 503s expected")
                    .isEqualTo(0);

                // All 300 requests accounted for
                assertThat(heldCount.get() + conflictCount.get() + soldOutCount.get())
                    .as("Round " + round + " all 300 requests must be accounted for")
                    .isEqualTo(totalRequests);

                // Exactly 10 HELD bookings in DB
                Integer dbHeldCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM bookings WHERE journey_id = ? AND status = 'HELD'",
                    Integer.class,
                    fixture.journeyId
                );
                assertThat(dbHeldCount)
                    .as("Round " + round + " exactly 10 HELD bookings in DB")
                    .isEqualTo(10);
                assertThat(heldCount.get())
                    .as("Round " + round + " exactly 10 successful 201 results")
                    .isEqualTo(10);

                // No user has more than 1 booking
                Integer usersWithMultipleBookings = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM (" +
                    "  SELECT user_id FROM bookings WHERE journey_id = ? AND status = 'HELD' " +
                    "  GROUP BY user_id HAVING COUNT(*) > 1" +
                    ") t",
                    Integer.class,
                    fixture.journeyId
                );
                assertThat(usersWithMultipleBookings)
                    .as("Round " + round + " no user has more than 1 HELD booking")
                    .isEqualTo(0);

                // Zero double-allocated seat-segments
                Integer duplicateSegments = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM (" +
                    "  SELECT seat_id, segment_index FROM seat_allocations WHERE journey_id = ? " +
                    "  GROUP BY seat_id, segment_index HAVING COUNT(*) > 1" +
                    ") t",
                    Integer.class,
                    fixture.journeyId
                );
                assertThat(duplicateSegments)
                    .as("Round " + round + " zero double-allocated seat-segments")
                    .isEqualTo(0);

                // Every HELD booking has exactly 5 allocation rows
                Integer mismatchedBookingSegments = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM (" +
                    "  SELECT b.id, (b.to_stop_index - b.from_stop_index) AS expected_segments, " +
                    "         COUNT(sa.segment_index) AS actual_segments " +
                    "  FROM bookings b " +
                    "  LEFT JOIN seat_allocations sa ON b.id = sa.booking_id " +
                    "  WHERE b.journey_id = ? AND b.status = 'HELD' " +
                    "  GROUP BY b.id, b.to_stop_index, b.from_stop_index " +
                    "  HAVING expected_segments != actual_segments" +
                    ") t",
                    Integer.class,
                    fixture.journeyId
                );
                assertThat(mismatchedBookingSegments)
                    .as("Round " + round + " every HELD booking must have exactly 5 allocations")
                    .isEqualTo(0);

            } finally {
                executor.shutdownNow();
                cleanupFixture(fixture);
            }
        }
    }
}
