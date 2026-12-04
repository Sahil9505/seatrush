package com.seatrush.redisgate;

import java.util.List;

public record ReconcileReport(long journeyId, int mismatchCount, boolean fixed, List<ReconcileMismatch> mismatches) {
}
