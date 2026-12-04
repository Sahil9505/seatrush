package com.seatrush.service;

import com.seatrush.availability.SegmentMask;
import com.seatrush.dto.BookingRequest;
import com.seatrush.dto.BookingResponse;
import com.seatrush.entity.Journey;
import com.seatrush.entity.JourneyStatus;
import com.seatrush.exception.ConflictingBookingException;
import com.seatrush.exception.GateUnavailableException;
import com.seatrush.exception.InvalidRouteException;
import com.seatrush.exception.JourneyNotFoundException;
import com.seatrush.exception.JourneyNotOpenException;
import com.seatrush.exception.LockTimeoutException;
import com.seatrush.exception.SoldOutException;
import com.seatrush.redisgate.RedisSeatGate;
import com.seatrush.redisgate.SeatMaskService;
import com.seatrush.repository.JourneyRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class BookingService {

    private static final Logger log = LoggerFactory.getLogger(BookingService.class);
    private static final int MAX_LOCK_TIMEOUT_RETRIES = 3;

    private final JourneyRepository journeyRepository;
    private final BookingAttemptService bookingAttemptService;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectProvider<RedisSeatGate> redisSeatGateProvider;
    private final SeatMaskService seatMaskService;
    private final String bookingGate;
    private final Counter driftCounter;

    public BookingService(
            JourneyRepository journeyRepository,
            BookingAttemptService bookingAttemptService,
            JdbcTemplate jdbcTemplate,
            ObjectProvider<RedisSeatGate> redisSeatGateProvider,
            SeatMaskService seatMaskService,
            MeterRegistry meterRegistry,
            @Value("${seatrush.booking.gate:db}") String bookingGate
    ) {
        this.journeyRepository = journeyRepository;
        this.bookingAttemptService = bookingAttemptService;
        this.jdbcTemplate = jdbcTemplate;
        this.redisSeatGateProvider = redisSeatGateProvider;
        this.seatMaskService = seatMaskService;
        this.bookingGate = bookingGate;
        this.driftCounter = Counter.builder("seatrush.redis.drift")
                .description("Count of seat allocations where Redis granted a seat that MySQL rejected as duplicate")
                .register(meterRegistry);
    }

    private record SeatInfo(long id, String coach, int seatNo) {}

    public BookingResponse book(Long userId, BookingRequest request) {
        return book(userId, null, request);
    }

    /**
     * Books a seat on a journey for the requested stop range.
     * The attempt loop itself is NOT transactional.
     */
    public BookingResponse book(Long userId, String idempotencyKey, BookingRequest request) {
        // 1. Validate: journey exists (404)
        Journey journey = journeyRepository.findById(request.journeyId())
            .orElseThrow(() -> new JourneyNotFoundException("Journey not found: " + request.journeyId()));

        // Validate: journey status is OPEN (409)
        if (journey.getStatus() != JourneyStatus.OPEN) {
            throw new JourneyNotOpenException("Journey is not open for booking: " + journey.getStatus());
        }

        // Validate: stopCount comes from train's train_stops
        Integer stopCount = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM train_stops WHERE train_id = ?",
            Integer.class,
            journey.getTrainId()
        );
        if (stopCount == null || stopCount < 2) {
            throw new InvalidRouteException("Train has invalid stop configuration: " + stopCount);
        }

        // Validate: 0 <= from < to <= stopCount-1
        int from = request.fromStopIndex();
        int to = request.toStopIndex();
        if (from < 0 || to <= from || to > stopCount - 1) {
            throw new InvalidRouteException("Invalid stop range [" + from + ", " + to + "] for stopCount " + stopCount);
        }

        boolean useRedisGate = "redis".equalsIgnoreCase(bookingGate);
        if (useRedisGate && (stopCount - 1) > RedisSeatGate.MAX_SEGMENTS) {
            throw new IllegalStateException(
                    "Redis gate supports at most " + RedisSeatGate.MAX_SEGMENTS + " segments, got " + (stopCount - 1));
        }

        // Validate: user has no overlapping HELD/CONFIRMED booking on this journey (409)
        Integer activeOverlaps = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM bookings " +
            "WHERE user_id = ? AND journey_id = ? " +
            "  AND (status = 'CONFIRMED' OR (status = 'HELD' AND (hold_expires_at IS NULL OR hold_expires_at > NOW()))) " +
            "  AND from_stop_index < ? AND to_stop_index > ?",
            Integer.class,
            userId, journey.getId(), to, from
        );
        if (activeOverlaps != null && activeOverlaps > 0) {
            throw new ConflictingBookingException("User already has an overlapping active booking on this journey");
        }

        // 2. reqMask = SegmentMask.requestMask(from, to, stopCount)
        long reqMask = SegmentMask.requestMask(from, to, stopCount);

        List<SeatInfo> seats = jdbcTemplate.query(
            "SELECT s.id, s.coach, s.seat_no FROM seats s WHERE s.train_id = ? ORDER BY s.id",
            (rs, rowNum) -> new SeatInfo(rs.getLong("id"), rs.getString("coach"), rs.getInt("seat_no")),
            journey.getTrainId()
        );
        if (seats.isEmpty()) {
            throw new SoldOutException("No seats available for the journey");
        }

        BigDecimal price = BigDecimal.valueOf((to - from) * 50.0).setScale(2, RoundingMode.HALF_UP);

        if (useRedisGate) {
            return bookWithRedisGate(journey.getId(), userId, idempotencyKey, from, to, reqMask, seats, price);
        }
        return bookWithDbGate(journey.getId(), userId, idempotencyKey, from, to, reqMask, seats, price);
    }

    private BookingResponse bookWithRedisGate(
            long journeyId,
            Long userId,
            String idempotencyKey,
            int from,
            int to,
            long reqMask,
            List<SeatInfo> seats,
            BigDecimal price
    ) {
        RedisSeatGate gate = redisSeatGateProvider.getIfAvailable();
        if (gate == null) {
            throw new GateUnavailableException("Redis seat gate is configured but unavailable");
        }

        Map<Long, SeatInfo> seatById = new HashMap<>(seats.size());
        for (SeatInfo seat : seats) {
            seatById.put(seat.id(), seat);
        }

        Set<Long> excludedSeatIds = new HashSet<>();
        int lockTimeoutRetries = 0;

        while (true) {
            RedisSeatGate.AllocateResult alloc;
            try {
                alloc = gate.allocate(journeyId, reqMask, excludedSeatIds);
                if (alloc.status() == RedisSeatGate.Status.NOT_LOADED) {
                    seatMaskService.loadIfAbsent(journeyId);
                    alloc = gate.allocate(journeyId, reqMask, excludedSeatIds);
                    if (alloc.status() == RedisSeatGate.Status.NOT_LOADED) {
                        throw new GateUnavailableException(
                                "Redis seat gate not loaded after loadIfAbsent for journey " + journeyId);
                    }
                }
            } catch (DataAccessException e) {
                throw new GateUnavailableException("Redis seat gate unavailable", e);
            }

            if (alloc.status() == RedisSeatGate.Status.NONE) {
                throw new SoldOutException("No available seats for the requested segment");
            }

            long seatId = alloc.seatId();
            SeatInfo chosenSeat = seatById.get(seatId);
            if (chosenSeat == null) {
                safeRelease(gate, journeyId, seatId, reqMask);
                excludedSeatIds.add(seatId);
                driftCounter.increment();
                log.warn("Redis-DB drift: unknown seat {} returned for journey {}; excluding and retrying",
                        seatId, journeyId);
                continue;
            }

            try {
                // Note: if the process dies between Redis allocate and the DB commit,
                // Redis holds a seat the DB does not; reconcile repairs it.
                // TODO(B06/B07): cancel and expiry will call gate.release(journeyId, seatId, reqMask).
                return bookingAttemptService.tryAllocate(
                        journeyId,
                        userId,
                        idempotencyKey,
                        from,
                        to,
                        chosenSeat.id(),
                        chosenSeat.coach(),
                        chosenSeat.seatNo(),
                        price
                );
            } catch (DuplicateKeyException e) {
                safeRelease(gate, journeyId, seatId, reqMask);
                excludedSeatIds.add(seatId);
                driftCounter.increment();
                log.warn("Redis-DB drift detected for journey {} seat {} (reqMask={}); releasing in Redis and retrying",
                        journeyId, seatId, reqMask);
            } catch (DataIntegrityViolationException e) {
                if (isDuplicateKeyViolation(e)) {
                    safeRelease(gate, journeyId, seatId, reqMask);
                    excludedSeatIds.add(seatId);
                    driftCounter.increment();
                    log.warn("Redis-DB drift detected for journey {} seat {} (reqMask={}); releasing in Redis and retrying",
                            journeyId, seatId, reqMask);
                } else {
                    safeRelease(gate, journeyId, seatId, reqMask);
                    throw e;
                }
            } catch (ConflictingBookingException e) {
                safeRelease(gate, journeyId, seatId, reqMask);
                throw e;
            } catch (ConcurrencyFailureException e) {
                safeRelease(gate, journeyId, seatId, reqMask);
                lockTimeoutRetries = retryOrThrowLockTimeout(lockTimeoutRetries);
            } catch (Exception e) {
                safeRelease(gate, journeyId, seatId, reqMask);
                if (isLockContentionException(e)) {
                    lockTimeoutRetries = retryOrThrowLockTimeout(lockTimeoutRetries);
                } else {
                    throw e;
                }
            }
        }
    }

    private void safeRelease(RedisSeatGate gate, long journeyId, long seatId, long reqMask) {
        try {
            gate.release(journeyId, seatId, reqMask);
        } catch (Exception releaseEx) {
            log.warn("Failed to release seat {} on journey {} during compensation: {}",
                    seatId, journeyId, releaseEx.getMessage());
        }
    }

    private int retryOrThrowLockTimeout(int lockTimeoutRetries) {
        int next = lockTimeoutRetries + 1;
        if (next > MAX_LOCK_TIMEOUT_RETRIES) {
            throw new LockTimeoutException("Seat allocation failed due to lock contention after "
                    + MAX_LOCK_TIMEOUT_RETRIES + " retries");
        }
        try {
            Thread.sleep(ThreadLocalRandom.current().nextInt(5, 25));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        return next;
    }

    private BookingResponse bookWithDbGate(
            long journeyId,
            Long userId,
            String idempotencyKey,
            int from,
            int to,
            long reqMask,
            List<SeatInfo> seats,
            BigDecimal price
    ) {
        Set<Long> triedSeats = new HashSet<>();
        int lockTimeoutRetries = 0;

        // 3. Attempt loop (the loop itself NOT transactional), with a per-request set triedSeats:
        // The UNIQUE(journey_id, seat_id, segment_index) constraint is the real guard and the read is only a hint.
        while (true) {
            // a. Read live occupancy and build one mask per seat; treat every seat in triedSeats as fully occupied.
            long[] seatMasks = new long[seats.size()];
            Map<Long, Integer> seatIndexMap = new HashMap<>(seats.size());
            for (int i = 0; i < seats.size(); i++) {
                SeatInfo seat = seats.get(i);
                seatIndexMap.put(seat.id(), i);
                if (triedSeats.contains(seat.id())) {
                    seatMasks[i] = ~0L; // Treat every seat in triedSeats as fully occupied
                }
            }

            jdbcTemplate.query(
                "SELECT seat_id, segment_index FROM seat_allocations WHERE journey_id = ?",
                rs -> {
                    long seatId = rs.getLong("seat_id");
                    int segmentIndex = rs.getInt("segment_index");
                    Integer idx = seatIndexMap.get(seatId);
                    if (idx != null && segmentIndex >= 0 && segmentIndex < 63) {
                        seatMasks[idx] |= (1L << segmentIndex);
                    }
                },
                journeyId
            );

            // findFirstFreeSeat. -1 -> 409 SOLD_OUT.
            int chosenIndex = SegmentMask.findFirstFreeSeat(seatMasks, reqMask);
            if (chosenIndex == -1) {
                throw new SoldOutException("No available seats for the requested segment");
            }

            SeatInfo chosenSeat = seats.get(chosenIndex);

            // b. In ONE new transaction: insert booking and seat_allocations rows in ASCENDING segment_index order.
            try {
                return bookingAttemptService.tryAllocate(
                    journeyId,
                    userId,
                    idempotencyKey,
                    from,
                    to,
                    chosenSeat.id(),
                    chosenSeat.coach(),
                    chosenSeat.seatNo(),
                    price
                );
            } catch (ConflictingBookingException e) {
                // Must propagate out of the retry loop (not be retried), transaction rolls back and releases lock
                throw e;
            } catch (DuplicateKeyException e) {
                // c. On a duplicate-key error: that seat has a committed conflicting row, so add it to triedSeats, roll back, go to (a).
                triedSeats.add(chosenSeat.id());
            } catch (DataIntegrityViolationException e) {
                if (isDuplicateKeyViolation(e)) {
                    triedSeats.add(chosenSeat.id());
                } else {
                    throw e;
                }
            } catch (ConcurrencyFailureException e) {
                // On a deadlock or lock-timeout: roll back and retry from (a) without adding to triedSeats,
                // at most 3 such retries per request, then fail with 503 and a clear error code (never SOLD_OUT).
                lockTimeoutRetries = retryOrThrowLockTimeout(lockTimeoutRetries);
            } catch (Exception e) {
                if (isLockContentionException(e)) {
                    lockTimeoutRetries = retryOrThrowLockTimeout(lockTimeoutRetries);
                } else {
                    throw e;
                }
            }
        }
    }

    private boolean isDuplicateKeyViolation(Throwable t) {
        if (t instanceof DuplicateKeyException) {
            return true;
        }
        while (t != null) {
            if (t instanceof SQLException sqlEx) {
                int err = sqlEx.getErrorCode();
                String state = sqlEx.getSQLState();
                if (err == 1062 || "23505".equals(state)) {
                    return true;
                }
            }
            t = t.getCause();
        }
        return false;
    }

    private boolean isLockContentionException(Throwable t) {
        if (t instanceof CannotAcquireLockException
                || t instanceof DeadlockLoserDataAccessException
                || t instanceof PessimisticLockingFailureException
                || t instanceof ConcurrencyFailureException) {
            return true;
        }
        while (t != null) {
            if (t instanceof SQLException sqlEx) {
                int err = sqlEx.getErrorCode();
                String state = sqlEx.getSQLState();
                if (err == 1213 || err == 1205 || "40001".equals(state) || "41000".equals(state)) {
                    return true;
                }
            }
            t = t.getCause();
        }
        return false;
    }
}
