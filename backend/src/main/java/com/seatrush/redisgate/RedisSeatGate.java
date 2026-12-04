package com.seatrush.redisgate;

import com.seatrush.exception.GateUnavailableException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Atomic Redis seat-mask gate backed by Lua scripts.
 *
 * Invariant: Redis is a fast gate only (MySQL remains the source of truth).
 * Supports at most 31 segments per journey (bits 0..30) because Redis Lua's bit library
 * operates on 32-bit signed integers; keeping bit 31 clear ensures all stored masks
 * stay non-negative under bit.bor and bit.band(..., bit.bnot(...)).
 */
@Component
@ConditionalOnProperty(name = "seatrush.booking.gate", havingValue = "redis")
public class RedisSeatGate {

    public static final int MAX_SEGMENTS = 31;
    public static final long MAX_MASK_VALUE = (1L << MAX_SEGMENTS) - 1L; // 0x7FFFFFFF

    public enum Status {
        ALLOCATED,
        NONE,
        NOT_LOADED
    }

    public record AllocateResult(Status status, Long seatId) {
        public static AllocateResult allocated(long seatId) {
            return new AllocateResult(Status.ALLOCATED, seatId);
        }

        public static AllocateResult none() {
            return new AllocateResult(Status.NONE, null);
        }

        public static AllocateResult notLoaded() {
            return new AllocateResult(Status.NOT_LOADED, null);
        }
    }

    private final StringRedisTemplate redisTemplate;
    private final String keyPrefix;
    private final DefaultRedisScript<Long> allocateScript;
    private final DefaultRedisScript<Long> releaseScript;
    private final DefaultRedisScript<Long> loadScript;

    public RedisSeatGate(
            StringRedisTemplate redisTemplate,
            @Value("${seatrush.redis.key-prefix:}") String keyPrefix
    ) {
        this.redisTemplate = redisTemplate;
        this.keyPrefix = keyPrefix == null ? "" : keyPrefix;

        this.allocateScript = new DefaultRedisScript<>();
        this.allocateScript.setLocation(new ClassPathResource("redis/allocate.lua"));
        this.allocateScript.setResultType(Long.class);

        this.releaseScript = new DefaultRedisScript<>();
        this.releaseScript.setLocation(new ClassPathResource("redis/release.lua"));
        this.releaseScript.setResultType(Long.class);

        this.loadScript = new DefaultRedisScript<>();
        this.loadScript.setLocation(new ClassPathResource("redis/load.lua"));
        this.loadScript.setResultType(Long.class);
    }

    public String seatsKey(long journeyId) {
        return keyPrefix + "journey:" + journeyId + ":seats";
    }

    public String orderKey(long journeyId) {
        return keyPrefix + "journey:" + journeyId + ":order";
    }

    public static void validateRequestMask(long reqMask) {
        if (reqMask <= 0 || reqMask > MAX_MASK_VALUE) {
            throw new IllegalArgumentException(
                    "Redis gate supports at most " + MAX_SEGMENTS + " segments (mask 1.." + MAX_MASK_VALUE + "), got: " + reqMask);
        }
    }

    public static void validateSeatMask(long seatMask) {
        if (seatMask < 0 || seatMask > MAX_MASK_VALUE) {
            throw new IllegalArgumentException(
                    "Redis gate supports at most " + MAX_SEGMENTS + " segments (mask 0.." + MAX_MASK_VALUE + "), got: " + seatMask);
        }
    }

    public AllocateResult allocate(long journeyId, long reqMask, Collection<Long> excludedSeatIds) {
        validateRequestMask(reqMask);

        String excludedArg = (excludedSeatIds == null || excludedSeatIds.isEmpty())
                ? ""
                : excludedSeatIds.stream().map(String::valueOf).collect(Collectors.joining(","));

        Long result = redisTemplate.execute(
                allocateScript,
                List.of(seatsKey(journeyId), orderKey(journeyId)),
                String.valueOf(reqMask),
                excludedArg
        );

        if (result == null) {
            throw new GateUnavailableException("Redis allocate script returned null for journey " + journeyId);
        }
        if (result == -2L) {
            return AllocateResult.notLoaded();
        }
        if (result == -1L) {
            return AllocateResult.none();
        }
        return AllocateResult.allocated(result);
    }

    public void release(long journeyId, long seatId, long reqMask) {
        validateRequestMask(reqMask);

        redisTemplate.execute(
                releaseScript,
                List.of(seatsKey(journeyId)),
                String.valueOf(seatId),
                String.valueOf(reqMask)
        );
    }

    public void load(long journeyId, Map<Long, Long> masks, boolean force) {
        List<Map.Entry<Long, Long>> sorted = masks.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
                .toList();

        List<String> args = new ArrayList<>(1 + sorted.size() * 2);
        args.add(force ? "1" : "0");
        for (Map.Entry<Long, Long> entry : sorted) {
            long seatMask = entry.getValue() == null ? 0L : entry.getValue();
            validateSeatMask(seatMask);
            args.add(String.valueOf(entry.getKey()));
            args.add(String.valueOf(seatMask));
        }

        redisTemplate.execute(
                loadScript,
                List.of(seatsKey(journeyId), orderKey(journeyId)),
                args.toArray()
        );
    }

    public Map<Long, Long> readMasks(long journeyId) {
        Map<Object, Object> entries = redisTemplate.opsForHash().entries(seatsKey(journeyId));
        Map<Long, Long> result = new HashMap<>(entries.size());
        for (Map.Entry<Object, Object> entry : entries.entrySet()) {
            long seatId = Long.parseLong(String.valueOf(entry.getKey()));
            long mask = Long.parseLong(String.valueOf(entry.getValue()));
            result.put(seatId, mask);
        }
        return result;
    }
}
