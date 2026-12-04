package com.seatrush;

import com.seatrush.availability.SegmentMask;
import com.seatrush.dto.BookingRequest;
import com.seatrush.dto.BookingResponse;
import com.seatrush.dto.IdempotencyResult;
import com.seatrush.entity.BookingStatus;
import com.seatrush.exception.IdempotencyInProgressException;
import com.seatrush.exception.SoldOutException;
import com.seatrush.redisgate.ReconcileMismatch;
import com.seatrush.redisgate.ReconcileReport;
import com.seatrush.redisgate.RedisSeatGate;
import com.seatrush.redisgate.SeatMaskService;
import com.seatrush.service.BookingAttemptService;
import com.seatrush.service.BookingService;
import com.seatrush.service.IdempotentBookingService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.ActiveProfiles;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

@SpringBootTest
@ActiveProfiles({"mysqltest", "redistest"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisGateConcurrencyTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private RedisSeatGate redisSeatGate;

    @Autowired
    private SeatMaskService seatMaskService;

    @Autowired
    private BookingService bookingService;

    @Autowired
    private IdempotentBookingService idempotentBookingService;

    @Autowired
    private MeterRegistry meterRegistry;

    @SpyBean
    private BookingAttemptService bookingAttemptService;

    @Value("${seatrush.redis.key-prefix}")
    private String keyPrefix;

    @BeforeAll
    void checkDatabaseAndPrefix() {
        String currentDb = jdbcTemplate.queryForObject("SELECT DATABASE()", String.class);
        assertThat(currentDb)
                .as("Target schema must be seatrush_test to ensure test safety")
                .isEqualTo("seatrush_test");

        assertThat(keyPrefix)
                .as("Test Redis key prefix must be non-empty and scoped with cc:")
                .startsWith("cc:");
    }

    @AfterAll
    void tearDown() {
        deleteRedisKeysByPrefix(keyPrefix);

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

    private void deleteRedisKeysByPrefix(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return;
        }
        List<String> keysToDelete = new ArrayList<>();
        ScanOptions options = ScanOptions.scanOptions().match(prefix + "*").count(500).build();
        try (Cursor<String> cursor = redisTemplate.scan(options)) {
            cursor.forEachRemaining(keysToDelete::add);
        }
        if (!keysToDelete.isEmpty()) {
            redisTemplate.delete(keysToDelete);
        }
    }

    private void deleteJourneyRedisKeys(long journeyId) {
        redisTemplate.delete(List.of(
                redisSeatGate.seatsKey(journeyId),
                redisSeatGate.orderKey(journeyId)
        ));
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

        for (int i = 0; i < 6; i++) {
            final int stationIdx = i;
            String code = "cc-" + roundTag.substring(0, Math.min(roundTag.length(), 4)) + stationIdx;
            KeyHolder kh = new GeneratedKeyHolder();
            jdbcTemplate.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO stations (code, name, city) VALUES (?, ?, ?)",
                        Statement.RETURN_GENERATED_KEYS
                );
                ps.setString(1, code);
                ps.setString(2, "cc-Station-" + stationIdx);
                ps.setString(3, "cc-City-" + stationIdx);
                return ps;
            }, kh);
            fixture.stationIds.add(kh.getKey().longValue());
        }

        String trainNo = "cc-rg-" + roundTag;
        KeyHolder trainKh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO trains (number, name) VALUES (?, ?)",
                    Statement.RETURN_GENERATED_KEYS
            );
            ps.setString(1, trainNo);
            ps.setString(2, "cc-RedisExpress-" + roundTag);
            return ps;
        }, trainKh);
        fixture.trainId = trainKh.getKey().longValue();

        for (int i = 0; i < 6; i++) {
            jdbcTemplate.update(
                    "INSERT INTO train_stops (train_id, stop_index, station_id, arrival_offset_min, departure_offset_min, distance_km) " +
                            "VALUES (?, ?, ?, ?, ?, ?)",
                    fixture.trainId, i, fixture.stationIds.get(i), i * 30, i * 30 + 5, i * 50
            );
        }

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
        if (fixture == null) {
            return;
        }
        if (fixture.journeyId != null) {
            deleteJourneyRedisKeys(fixture.journeyId);
            jdbcTemplate.update("DELETE FROM seat_allocations WHERE journey_id = ?", fixture.journeyId);
            jdbcTemplate.update("DELETE FROM bookings WHERE journey_id = ?", fixture.journeyId);
            jdbcTemplate.update("DELETE FROM journeys WHERE id = ?", fixture.journeyId);
        }
        for (Long userId : fixture.userIds) {
            jdbcTemplate.update("DELETE FROM idempotency_keys WHERE user_id = ?", userId);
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

    // 1. Model test: 500 random states compared against SegmentMask.findFirstFreeSeat
    @Test
    void test1_modelTest_500RandomStates_matchesJavaReference() {
        Random random = new Random(42L);
        final long journeyId = 900_001L;
        final int stopCount = 6; // 5 segments
        final int maxMask = 1 << (stopCount - 1);

        try {
            for (int iter = 0; iter < 500; iter++) {
                long[] seatIds = new long[10];
                long[] initialMasks = new long[10];
                Map<Long, Long> loadMap = new LinkedHashMap<>();

                for (int i = 0; i < 10; i++) {
                    seatIds[i] = 1000L + i;
                    initialMasks[i] = random.nextInt(maxMask);
                    loadMap.put(seatIds[i], initialMasks[i]);
                }

                int from = random.nextInt(stopCount - 1);
                int to = from + 1 + random.nextInt(stopCount - 1 - from);
                long reqMask = SegmentMask.requestMask(from, to, stopCount);

                Set<Long> excluded = new HashSet<>();
                long[] refMasks = new long[10];
                for (int i = 0; i < 10; i++) {
                    if (random.nextDouble() < 0.30) {
                        excluded.add(seatIds[i]);
                        refMasks[i] = ~0L;
                    } else {
                        refMasks[i] = initialMasks[i];
                    }
                }

                redisSeatGate.load(journeyId, loadMap, true);
                RedisSeatGate.AllocateResult actual = redisSeatGate.allocate(journeyId, reqMask, excluded);

                int expectedIdx = SegmentMask.findFirstFreeSeat(refMasks, reqMask);
                if (expectedIdx == -1) {
                    assertThat(actual.status()).isEqualTo(RedisSeatGate.Status.NONE);
                } else {
                    assertThat(actual.status()).isEqualTo(RedisSeatGate.Status.ALLOCATED);
                    assertThat(actual.seatId()).isEqualTo(seatIds[expectedIdx]);
                }

                Map<Long, Long> stored = redisSeatGate.readMasks(journeyId);
                for (int i = 0; i < 10; i++) {
                    long expectedStored = (i == expectedIdx)
                            ? SegmentMask.book(initialMasks[i], reqMask)
                            : initialMasks[i];
                    assertThat(stored.get(seatIds[i])).isEqualTo(expectedStored);
                }
            }
        } finally {
            deleteJourneyRedisKeys(journeyId);
        }
    }

    // 2. Release: allocate then release restores the mask; releasing twice changes nothing
    @Test
    void test2_releaseRestoresMask_andIsIdempotent() {
        final long journeyId = 900_002L;
        try {
            Map<Long, Long> initial = new LinkedHashMap<>();
            initial.put(101L, 0L);
            initial.put(102L, 3L);  // segments 0..1 occupied
            initial.put(103L, 31L); // all occupied
            redisSeatGate.load(journeyId, initial, true);

            long reqMask = SegmentMask.requestMask(2, 4, 6); // 12 (segments 2..3)
            RedisSeatGate.AllocateResult first = redisSeatGate.allocate(journeyId, reqMask, List.of());
            assertThat(first.status()).isEqualTo(RedisSeatGate.Status.ALLOCATED);
            assertThat(first.seatId()).isEqualTo(101L);

            RedisSeatGate.AllocateResult second = redisSeatGate.allocate(journeyId, reqMask, List.of());
            assertThat(second.status()).isEqualTo(RedisSeatGate.Status.ALLOCATED);
            assertThat(second.seatId()).isEqualTo(102L);
            assertThat(redisSeatGate.readMasks(journeyId).get(102L)).isEqualTo(15L);

            redisSeatGate.release(journeyId, 102L, reqMask);
            assertThat(redisSeatGate.readMasks(journeyId).get(102L)).isEqualTo(3L);

            // Releasing twice is a no-op
            redisSeatGate.release(journeyId, 102L, reqMask);
            Map<Long, Long> after = redisSeatGate.readMasks(journeyId);
            assertThat(after.get(101L)).isEqualTo(12L);
            assertThat(after.get(102L)).isEqualTo(3L);
            assertThat(after.get(103L)).isEqualTo(31L);
        } finally {
            deleteJourneyRedisKeys(journeyId);
        }
    }

    // 3. Redis-only concurrency: 200 threads whole route + 300 threads random ranges (5 rounds)
    @Test
    void test3_redisOnlyConcurrency_200WholeRoute_and_300RandomRanges() throws InterruptedException {
        for (int round = 1; round <= 5; round++) {
            long wholeJourneyId = 910_000L + round;
            long randomJourneyId = 920_000L + round;

            Map<Long, Long> zeroMasks = new LinkedHashMap<>();
            for (long seatId = 1; seatId <= 10; seatId++) {
                zeroMasks.put(seatId, 0L);
            }

            try {
                // Part A: 200 threads, whole route, 10 seats -> 10 distinct seats, 190 NONE
                redisSeatGate.load(wholeJourneyId, zeroMasks, true);
                final long wholeMask = SegmentMask.requestMask(0, 5, 6);
                final int wholeThreads = 200;

                ExecutorService wholeExec = Executors.newFixedThreadPool(64);
                CountDownLatch wholeStart = new CountDownLatch(1);
                CountDownLatch wholeDone = new CountDownLatch(wholeThreads);
                List<Long> allocatedSeats = new CopyOnWriteArrayList<>();
                AtomicInteger noneCount = new AtomicInteger(0);
                List<Throwable> errors = new CopyOnWriteArrayList<>();

                try {
                    for (int i = 0; i < wholeThreads; i++) {
                        wholeExec.submit(() -> {
                            try {
                                wholeStart.await();
                                RedisSeatGate.AllocateResult res = redisSeatGate.allocate(wholeJourneyId, wholeMask, List.of());
                                if (res.status() == RedisSeatGate.Status.ALLOCATED) {
                                    allocatedSeats.add(res.seatId());
                                } else if (res.status() == RedisSeatGate.Status.NONE) {
                                    noneCount.incrementAndGet();
                                } else {
                                    errors.add(new IllegalStateException("Unexpected status: " + res.status()));
                                }
                            } catch (Throwable t) {
                                errors.add(t);
                            } finally {
                                wholeDone.countDown();
                            }
                        });
                    }
                    wholeStart.countDown();
                    assertThat(wholeDone.await(30, TimeUnit.SECONDS)).isTrue();
                } finally {
                    wholeExec.shutdownNow();
                }

                assertThat(errors).isEmpty();
                assertThat(allocatedSeats).hasSize(10);
                assertThat(new HashSet<>(allocatedSeats)).hasSize(10);
                assertThat(noneCount.get()).isEqualTo(190);

                // Part B: 300 threads, random ranges -> no (seat, segment) granted twice
                redisSeatGate.load(randomJourneyId, zeroMasks, true);
                final int randomThreads = 300;
                Random rng = new Random(100L + round);
                int[][] ranges = new int[randomThreads][2];
                for (int i = 0; i < randomThreads; i++) {
                    int from = rng.nextInt(5);
                    int to = from + 1 + rng.nextInt(5 - from);
                    ranges[i][0] = from;
                    ranges[i][1] = to;
                }

                record Grant(long seatId, int from, int to) {}
                List<Grant> grants = new CopyOnWriteArrayList<>();
                ExecutorService randExec = Executors.newFixedThreadPool(64);
                CountDownLatch randStart = new CountDownLatch(1);
                CountDownLatch randDone = new CountDownLatch(randomThreads);

                try {
                    for (int i = 0; i < randomThreads; i++) {
                        final int from = ranges[i][0];
                        final int to = ranges[i][1];
                        final long reqMask = SegmentMask.requestMask(from, to, 6);
                        randExec.submit(() -> {
                            try {
                                randStart.await();
                                RedisSeatGate.AllocateResult res = redisSeatGate.allocate(randomJourneyId, reqMask, List.of());
                                if (res.status() == RedisSeatGate.Status.ALLOCATED) {
                                    grants.add(new Grant(res.seatId(), from, to));
                                } else if (res.status() != RedisSeatGate.Status.NONE) {
                                    errors.add(new IllegalStateException("Unexpected status: " + res.status()));
                                }
                            } catch (Throwable t) {
                                errors.add(t);
                            } finally {
                                randDone.countDown();
                            }
                        });
                    }
                    randStart.countDown();
                    assertThat(randDone.await(30, TimeUnit.SECONDS)).isTrue();
                } finally {
                    randExec.shutdownNow();
                }

                assertThat(errors).isEmpty();
                Set<String> grantedSeatSegments = new HashSet<>();
                Map<Long, Long> expectedMasks = new HashMap<>(zeroMasks);
                for (Grant g : grants) {
                    for (int seg = g.from(); seg < g.to(); seg++) {
                        assertThat(grantedSeatSegments.add(g.seatId() + ":" + seg))
                                .as("Round %d: seat %d segment %d granted twice", round, g.seatId(), seg)
                                .isTrue();
                    }
                    long req = SegmentMask.requestMask(g.from(), g.to(), 6);
                    expectedMasks.compute(g.seatId(), (k, v) -> (v == null ? 0L : v) | req);
                }
                assertThat(redisSeatGate.readMasks(randomJourneyId)).containsExactlyInAnyOrderEntriesOf(expectedMasks);
            } finally {
                deleteJourneyRedisKeys(wholeJourneyId);
                deleteJourneyRedisKeys(randomJourneyId);
            }
        }
    }

    // 4. Full path: 100 threads, whole route, 10 seats, 5 rounds
    @Test
    void test4_fullPath_100threads_wholeRoute_10Held_90SoldOut_zeroDrift() throws InterruptedException {
        final int userCount = 100;

        for (int round = 1; round <= 5; round++) {
            String roundTag = "t4r" + round + (int) (System.currentTimeMillis() % 1000);
            Fixture fixture = createFixture(roundTag, userCount);
            double driftBefore = meterRegistry.counter("seatrush.redis.drift").count();

            ExecutorService executor = Executors.newFixedThreadPool(userCount);
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch doneGate = new CountDownLatch(userCount);

            AtomicInteger heldCount = new AtomicInteger(0);
            AtomicInteger soldOutCount = new AtomicInteger(0);
            List<Throwable> unexpected = new CopyOnWriteArrayList<>();

            try {
                for (int i = 0; i < userCount; i++) {
                    final long userId = fixture.userIds.get(i);
                    executor.submit(() -> {
                        try {
                            startGate.await();
                            BookingResponse resp = bookingService.book(
                                    userId,
                                    new BookingRequest(fixture.journeyId, 0, 5)
                            );
                            if (resp.status() == BookingStatus.HELD) {
                                heldCount.incrementAndGet();
                            } else {
                                unexpected.add(new IllegalStateException("Unexpected status: " + resp.status()));
                            }
                        } catch (SoldOutException e) {
                            soldOutCount.incrementAndGet();
                        } catch (Throwable t) {
                            unexpected.add(t);
                        } finally {
                            doneGate.countDown();
                        }
                    });
                }

                startGate.countDown();
                assertThat(doneGate.await(30, TimeUnit.SECONDS)).isTrue();

                assertThat(unexpected).isEmpty();
                assertThat(heldCount.get()).isEqualTo(10);
                assertThat(soldOutCount.get()).isEqualTo(90);

                Integer totalAllocations = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM seat_allocations WHERE journey_id = ?",
                        Integer.class,
                        fixture.journeyId
                );
                assertThat(totalAllocations).isEqualTo(50);

                Integer doubleAllocations = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM (SELECT seat_id, segment_index FROM seat_allocations " +
                                "WHERE journey_id = ? GROUP BY seat_id, segment_index HAVING COUNT(*) > 1) d",
                        Integer.class,
                        fixture.journeyId
                );
                assertThat(doubleAllocations).isZero();

                double driftAfter = meterRegistry.counter("seatrush.redis.drift").count();
                assertThat(driftAfter - driftBefore).isZero();

                ReconcileReport report = seatMaskService.reconcile(fixture.journeyId, false);
                assertThat(report.mismatches()).isEmpty();
            } finally {
                executor.shutdownNow();
                cleanupFixture(fixture);
            }
        }
    }

    // 5. State loss: delete journey Redis keys between two waves of requests (5 rounds)
    @Test
    void test5_stateLoss_deleteKeysBetweenWaves_recoversCorrectly() throws InterruptedException {
        for (int round = 1; round <= 5; round++) {
            String roundTag = "t5r" + round + (int) (System.currentTimeMillis() % 1000);
            Fixture fixture = createFixture(roundTag, 30);

            ExecutorService wave1Exec = Executors.newFixedThreadPool(5);
            ExecutorService wave2Exec = Executors.newFixedThreadPool(25);
            try {
                // Wave 1: 5 bookings on segments 0..3 -> 5 seats partially occupied
                CountDownLatch w1Start = new CountDownLatch(1);
                CountDownLatch w1Done = new CountDownLatch(5);
                AtomicInteger w1Held = new AtomicInteger(0);
                List<Throwable> errors = new CopyOnWriteArrayList<>();

                for (int i = 0; i < 5; i++) {
                    final long userId = fixture.userIds.get(i);
                    wave1Exec.submit(() -> {
                        try {
                            w1Start.await();
                            BookingResponse resp = bookingService.book(userId, new BookingRequest(fixture.journeyId, 0, 3));
                            if (resp.status() == BookingStatus.HELD) {
                                w1Held.incrementAndGet();
                            }
                        } catch (Throwable t) {
                            errors.add(t);
                        } finally {
                            w1Done.countDown();
                        }
                    });
                }
                w1Start.countDown();
                assertThat(w1Done.await(30, TimeUnit.SECONDS)).isTrue();
                assertThat(errors).isEmpty();
                assertThat(w1Held.get()).isEqualTo(5);

                // Simulate Redis key loss for this journey
                deleteJourneyRedisKeys(fixture.journeyId);
                assertThat(redisTemplate.hasKey(redisSeatGate.seatsKey(fixture.journeyId))).isFalse();
                assertThat(redisTemplate.hasKey(redisSeatGate.orderKey(fixture.journeyId))).isFalse();

                // Wave 2: 25 users request whole route (0..5); only remaining 5 untouched seats fit
                CountDownLatch w2Start = new CountDownLatch(1);
                CountDownLatch w2Done = new CountDownLatch(25);
                AtomicInteger w2Held = new AtomicInteger(0);
                AtomicInteger w2SoldOut = new AtomicInteger(0);

                for (int i = 5; i < 30; i++) {
                    final long userId = fixture.userIds.get(i);
                    wave2Exec.submit(() -> {
                        try {
                            w2Start.await();
                            BookingResponse resp = bookingService.book(userId, new BookingRequest(fixture.journeyId, 0, 5));
                            if (resp.status() == BookingStatus.HELD) {
                                w2Held.incrementAndGet();
                            }
                        } catch (SoldOutException e) {
                            w2SoldOut.incrementAndGet();
                        } catch (Throwable t) {
                            errors.add(t);
                        } finally {
                            w2Done.countDown();
                        }
                    });
                }
                w2Start.countDown();
                assertThat(w2Done.await(30, TimeUnit.SECONDS)).isTrue();

                assertThat(errors).isEmpty();
                assertThat(w2Held.get()).isEqualTo(5);
                assertThat(w2SoldOut.get()).isEqualTo(20);

                Integer doubleAllocations = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM (SELECT seat_id, segment_index FROM seat_allocations " +
                                "WHERE journey_id = ? GROUP BY seat_id, segment_index HAVING COUNT(*) > 1) d",
                        Integer.class,
                        fixture.journeyId
                );
                assertThat(doubleAllocations).isZero();

                ReconcileReport report = seatMaskService.reconcile(fixture.journeyId, false);
                assertThat(report.mismatches()).isEmpty();
            } finally {
                wave1Exec.shutdownNow();
                wave2Exec.shutdownNow();
                cleanupFixture(fixture);
            }
        }
    }

    // 6. Compensation: @SpyBean on BookingAttemptService throws once -> Redis mask unchanged and equals DB
    @Test
    void test6_compensation_spyBeanThrowsOnce_redisMaskRestoredAndEqualsDb() {
        for (int round = 1; round <= 5; round++) {
            String roundTag = "t6r" + round + (int) (System.currentTimeMillis() % 1000);
            Fixture fixture = createFixture(roundTag, 2);
            AtomicBoolean failOnce = new AtomicBoolean(true);

            try {
                // Pre-book segment 0..2 on seat 0 so we verify non-zero mask restoration too
                BookingResponse pre = bookingService.book(
                        fixture.userIds.get(0),
                        new BookingRequest(fixture.journeyId, 0, 2)
                );
                assertThat(pre.status()).isEqualTo(BookingStatus.HELD);
                Map<Long, Long> masksBefore = redisSeatGate.readMasks(fixture.journeyId);

                Mockito.doAnswer(invocation -> {
                    if (failOnce.compareAndSet(true, false)) {
                        throw new RuntimeException("simulated DB failure");
                    }
                    return invocation.callRealMethod();
                }).when(bookingAttemptService).tryAllocate(
                        eq(fixture.journeyId),
                        anyLong(),
                        any(),
                        anyInt(),
                        anyInt(),
                        anyLong(),
                        anyString(),
                        anyInt(),
                        any()
                );

                assertThatThrownBy(() -> bookingService.book(
                        fixture.userIds.get(1),
                        new BookingRequest(fixture.journeyId, 2, 5)
                ))
                        .isInstanceOf(RuntimeException.class)
                        .hasMessage("simulated DB failure");

                // Redis mask must be restored and equal DB
                Map<Long, Long> masksAfter = redisSeatGate.readMasks(fixture.journeyId);
                assertThat(masksAfter).containsExactlyInAnyOrderEntriesOf(masksBefore);
                assertThat(seatMaskService.reconcile(fixture.journeyId, false).mismatches()).isEmpty();

                Integer user2Bookings = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM bookings WHERE user_id = ?",
                        Integer.class,
                        fixture.userIds.get(1)
                );
                assertThat(user2Bookings).isZero();
            } finally {
                failOnce.set(false);
                Mockito.reset(bookingAttemptService);
                cleanupFixture(fixture);
            }
        }
    }

    // 7. Reconcile: corrupt Redis mask -> report shows exact seat; fix=true repairs; next report empty
    @Test
    void test7_reconcile_detectsWrongMask_andFixTrueRepairsIt() {
        for (int round = 1; round <= 5; round++) {
            String roundTag = "t7r" + round + (int) (System.currentTimeMillis() % 1000);
            Fixture fixture = createFixture(roundTag, 1);

            try {
                BookingResponse resp = bookingService.book(
                        fixture.userIds.get(0),
                        new BookingRequest(fixture.journeyId, 0, 2)
                );
                assertThat(resp.status()).isEqualTo(BookingStatus.HELD);

                long corruptedSeatId = fixture.seatIds.get(3);
                redisTemplate.opsForHash().put(
                        redisSeatGate.seatsKey(fixture.journeyId),
                        String.valueOf(corruptedSeatId),
                        "21"
                );

                ReconcileReport reportOnly = seatMaskService.reconcile(fixture.journeyId, false);
                assertThat(reportOnly.fixed()).isFalse();
                assertThat(reportOnly.mismatches())
                        .containsExactly(new ReconcileMismatch(corruptedSeatId, 21L, 0L));

                ReconcileReport fixedReport = seatMaskService.reconcile(fixture.journeyId, true);
                assertThat(fixedReport.fixed()).isTrue();
                assertThat(fixedReport.mismatches())
                        .containsExactly(new ReconcileMismatch(corruptedSeatId, 21L, 0L));

                ReconcileReport afterFix = seatMaskService.reconcile(fixture.journeyId, false);
                assertThat(afterFix.mismatches()).isEmpty();
                assertThat(afterFix.mismatchCount()).isZero();
            } finally {
                cleanupFixture(fixture);
            }
        }
    }

    // 8. Retry storm (20 threads, one key) with gate=redis -> exactly 1 booking
    @Test
    void test8_retryStorm_20threads_oneKey_gateRedis_exactlyOneBooking() throws InterruptedException {
        final int threads = 20;

        for (int round = 1; round <= 5; round++) {
            String roundTag = "t8r" + round + (int) (System.currentTimeMillis() % 1000);
            Fixture fixture = createFixture(roundTag, 1);

            ExecutorService executor = Executors.newFixedThreadPool(threads);
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch doneGate = new CountDownLatch(threads);

            AtomicInteger success201Count = new AtomicInteger(0);
            AtomicInteger inProgressCount = new AtomicInteger(0);
            List<Long> bookingIds = new CopyOnWriteArrayList<>();
            List<Throwable> unexpected = new CopyOnWriteArrayList<>();

            final long userId = fixture.userIds.get(0);
            final String idemKey = "cc-rg-storm-" + roundTag;
            final BookingRequest request = new BookingRequest(fixture.journeyId, 0, 5);

            try {
                for (int i = 0; i < threads; i++) {
                    executor.submit(() -> {
                        try {
                            startGate.await();
                            IdempotencyResult res = idempotentBookingService.book(userId, idemKey, request);
                            if (res.statusCode() == 201 && res.bookingResponse() != null) {
                                success201Count.incrementAndGet();
                                bookingIds.add(res.bookingResponse().bookingId());
                            } else {
                                unexpected.add(new IllegalStateException("Unexpected status: " + res.statusCode()));
                            }
                        } catch (IdempotencyInProgressException e) {
                            inProgressCount.incrementAndGet();
                        } catch (Throwable t) {
                            unexpected.add(t);
                        } finally {
                            doneGate.countDown();
                        }
                    });
                }

                startGate.countDown();
                assertThat(doneGate.await(30, TimeUnit.SECONDS)).isTrue();

                assertThat(unexpected).isEmpty();
                assertThat(success201Count.get()).isGreaterThanOrEqualTo(1);
                assertThat(success201Count.get() + inProgressCount.get()).isEqualTo(threads);
                assertThat(new HashSet<>(bookingIds)).hasSize(1);

                Integer bookingCount = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM bookings WHERE journey_id = ?",
                        Integer.class,
                        fixture.journeyId
                );
                assertThat(bookingCount).isEqualTo(1);

                Integer allocCount = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM seat_allocations WHERE journey_id = ?",
                        Integer.class,
                        fixture.journeyId
                );
                assertThat(allocCount).isEqualTo(5);

                assertThat(seatMaskService.reconcile(fixture.journeyId, false).mismatches()).isEmpty();
            } finally {
                executor.shutdownNow();
                cleanupFixture(fixture);
            }
        }
    }
}
