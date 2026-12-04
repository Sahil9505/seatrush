# Decisions (append only. Do not re-debate.)

D1. MySQL is the source of truth; Redis is a fast gate in front of it.
    Why: Redis can restart or drift. DB constraints guarantee correctness.
D2. Seat allocation in SQL: UPDATE sections SET seats_taken = seats_taken + 1
    WHERE id = ? AND seats_taken < capacity. 0 rows affected = section full.
    Why: atomic, no explicit locks needed, correct under any concurrency.
D3. UNIQUE (student_id, section_id) on registrations.
    Re-registering after a drop REUSES the existing row (status DROPPED -> CONFIRMED).
D4. Build DB-only version first, measure baseline with k6, then add Redis and re-measure.
    Why: before/after numbers are the CV proof.
D5. Idempotency key scope = (user_id, Idempotency-Key). Same key + different request
    body = 422. Same key + same body = stored response replayed.
D6. Waitlist ordered by created_at (ms precision). Promotion happens inside the same
    DB transaction as the drop.
D7. Auth: JWT, roles USER and ADMIN.
D8. Redis seat counters are rebuilt from MySQL on startup and via an admin endpoint.
D9. Functional tests run on H2 (profile "test"). Concurrency and Redis tests run on real MySQL/Redis from docker-compose (profile "mysqltest", schema seatrush_test). H2 results are never used as concurrency evidence.
D10. takeSeat runs BEFORE the registration insert. Reason: InnoDB FK check takes an S lock on the sections row; a later UPDATE needs X; concurrent S->X upgrades deadlock. Supersedes the ordering reasoning in T06.

D11. Pivot: SeatRush becomes a train seat booking engine; docs/SPEC.md is the source of truth. Course version tagged v1-course-registration. Supersedes D2 (counter claim), D3 (row reuse) and D6 (FIFO waitlist). D1, D4, D5, D7, D9 and D10 still apply (D8: counters become seat masks).
D12. Migrations squashed: V1__init.sql is replaced by the train schema. Allowed because nothing is deployed; dev DBs are recreated.
D13. Course-version T09 baseline skipped; the k6 harness is built once for the train version (K1).
D14. Idempotency keys are scoped per user: PRIMARY KEY (user_id, idem_key), added by migration V2. D5 stands. Reason: a global key lets one user's string block everyone else's.
D15. Lock order rule: user row first, then booking and allocation rows, always. Inside tryAllocate's transaction, acquire an exclusive per-user lock (SELECT id FROM users WHERE id = ? FOR UPDATE) before the overlap check. Overlap throws ConflictingBookingException (409) which rolls back the transaction and releases the lock. Reason: serializes bookings per user and eliminates race conditions where parallel requests with different idempotency keys both pass pre-checks and over-allocate seats.
D16. Redis seat gate (B05):
     - Structure: per-journey hash `<prefix>journey:{id}:seats` (seatId -> decimal bitmask) and list `<prefix>journey:{id}:order` (ascending seatIds). `load.lua` writes the hash first and the order list last so `EXISTS(order)` acts as the atomic loaded sentinel; `allocate.lua` returns `-2` if absent, `-1` if sold out, or the lowest-order free `seatId`.
     - 31-segment limit: Redis Lua's `bit` library operates on 32-bit signed integers; capping journeys in Redis mode at 31 segments (bits 0..30) keeps sign bit 31 always 0 so `bit.bor` and `bit.band(mask, bit.bnot(req))` always format as non-negative integers via `string.format("%d", ...)`.
     - Fail closed: when `seatrush.booking.gate=redis`, if `loadIfAbsent` cannot load the journey or Redis throws a connection/access error, booking fails closed with HTTP 503 (`GATE_UNAVAILABLE`) rather than falling back silently to DB-only scanning.
     - Drift & compensation: if MySQL rejects a Redis-allocated seat with `DuplicateKey`, `BookingService` releases the seat in Redis, adds it to `excludedSeatIds`, increments Micrometer counter `seatrush.redis.drift`, logs `WARN`, and retries; on `ConflictingBookingException`, lock timeout, or any other exception it compensates with `release.lua`. Process death between Redis allocate and DB commit leaves Redis holding a seat the DB does not; startup/admin reconciliation repairs it from `seat_allocations`.
     - Key cleanup: never use `FLUSHALL`, `FLUSHDB`, or `KEYS *`; always delete only keys under a known prefix using `SCAN` with `MATCH`.
