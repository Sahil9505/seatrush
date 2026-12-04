package com.seatrush.redisgate;

import com.seatrush.entity.Journey;
import com.seatrush.exception.GateUnavailableException;
import com.seatrush.exception.InvalidRouteException;
import com.seatrush.exception.JourneyNotFoundException;
import com.seatrush.repository.JourneyRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class SeatMaskService {

    private final JdbcTemplate jdbcTemplate;
    private final JourneyRepository journeyRepository;
    private final ObjectProvider<RedisSeatGate> redisSeatGateProvider;

    public SeatMaskService(
            JdbcTemplate jdbcTemplate,
            JourneyRepository journeyRepository,
            ObjectProvider<RedisSeatGate> redisSeatGateProvider
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.journeyRepository = journeyRepository;
        this.redisSeatGateProvider = redisSeatGateProvider;
    }

    /**
     * Builds per-seat bitmasks from MySQL seat_allocations in ascending seat_id order.
     */
    public Map<Long, Long> buildDbMasks(long journeyId) {
        Journey journey = journeyRepository.findById(journeyId)
                .orElseThrow(() -> new JourneyNotFoundException("Journey not found: " + journeyId));

        Integer stopCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM train_stops WHERE train_id = ?",
                Integer.class,
                journey.getTrainId()
        );
        if (stopCount == null || stopCount < 2) {
            throw new InvalidRouteException("Train has invalid stop configuration: " + stopCount);
        }
        int segmentCount = stopCount - 1;
        if (segmentCount > RedisSeatGate.MAX_SEGMENTS) {
            throw new IllegalStateException(
                    "Redis gate supports at most " + RedisSeatGate.MAX_SEGMENTS + " segments, but journey "
                            + journeyId + " has " + segmentCount + " segments");
        }

        List<Long> seatIds = jdbcTemplate.queryForList(
                "SELECT id FROM seats WHERE train_id = ? ORDER BY id ASC",
                Long.class,
                journey.getTrainId()
        );

        Map<Long, Long> masks = new LinkedHashMap<>(seatIds.size());
        for (Long seatId : seatIds) {
            masks.put(seatId, 0L);
        }

        jdbcTemplate.query(
                "SELECT seat_id, segment_index FROM seat_allocations WHERE journey_id = ?",
                rs -> {
                    long seatId = rs.getLong("seat_id");
                    int segmentIndex = rs.getInt("segment_index");
                    if (segmentIndex < 0 || segmentIndex >= RedisSeatGate.MAX_SEGMENTS) {
                        throw new IllegalStateException(
                                "Segment index " + segmentIndex + " exceeds Redis gate "
                                        + RedisSeatGate.MAX_SEGMENTS + "-segment limit");
                    }
                    masks.computeIfPresent(seatId, (id, mask) -> mask | (1L << segmentIndex));
                },
                journeyId
        );

        return masks;
    }

    public void loadIfAbsent(long journeyId) {
        RedisSeatGate gate = requireGate();
        Map<Long, Long> dbMasks = buildDbMasks(journeyId);
        try {
            gate.load(journeyId, dbMasks, false);
        } catch (DataAccessException e) {
            throw new GateUnavailableException("Failed to load Redis seat masks for journey " + journeyId, e);
        }
    }

    public ReconcileReport reconcile(long journeyId, boolean fix) {
        RedisSeatGate gate = requireGate();
        Map<Long, Long> dbMasks = buildDbMasks(journeyId);
        Map<Long, Long> redisMasks;
        try {
            redisMasks = gate.readMasks(journeyId);
        } catch (DataAccessException e) {
            throw new GateUnavailableException("Failed to read Redis seat masks for journey " + journeyId, e);
        }

        List<ReconcileMismatch> mismatches = new ArrayList<>();
        for (Map.Entry<Long, Long> entry : dbMasks.entrySet()) {
            long seatId = entry.getKey();
            long dbMask = entry.getValue();
            Long redisMask = redisMasks.get(seatId);
            if (!Objects.equals(redisMask, dbMask)) {
                mismatches.add(new ReconcileMismatch(seatId, redisMask, dbMask));
            }
        }
        for (Map.Entry<Long, Long> entry : redisMasks.entrySet()) {
            long seatId = entry.getKey();
            if (!dbMasks.containsKey(seatId)) {
                mismatches.add(new ReconcileMismatch(seatId, entry.getValue(), null));
            }
        }
        mismatches.sort(Comparator.comparingLong(ReconcileMismatch::seatId));

        if (fix) {
            try {
                gate.load(journeyId, dbMasks, true);
            } catch (DataAccessException e) {
                throw new GateUnavailableException("Failed to force-load Redis seat masks for journey " + journeyId, e);
            }
        }

        return new ReconcileReport(journeyId, mismatches.size(), fix, mismatches);
    }

    private RedisSeatGate requireGate() {
        RedisSeatGate gate = redisSeatGateProvider.getIfAvailable();
        if (gate == null) {
            throw new GateUnavailableException("Redis seat gate is not active");
        }
        return gate;
    }
}
