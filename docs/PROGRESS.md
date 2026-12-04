# Progress (AI: read this first, update it last)
## Done
- [x] P01-P04 Pivot, schema squash, seed.
- [x] B01-B04 Bitmask, naive, DB-correct booking, idempotency.
- [x] B04b Serialize bookings per user (D15).
- [x] B05 Redis fast gate (D16).
## Next
1. K1 First k6 run (opening-minute rush, 2,000 users, verify.sql, RESULTS.md)
## Known issues: none
## Last session summary
- B05 implemented and statically verified (allocate/release/load Lua, RedisSeatGate, SeatMaskService, startup/admin reconcile, BookingService Redis gate, RedisGateConcurrencyTest, D16); runtime test run pending user execution.
