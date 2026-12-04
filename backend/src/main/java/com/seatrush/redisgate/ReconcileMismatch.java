package com.seatrush.redisgate;

public record ReconcileMismatch(long seatId, Long redisMask, Long dbMask) {
}
