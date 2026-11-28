# Progress (AI: read this first, update it last)
## Done
- [x] P01-P04 Pivot, schema squash, seed.
- [x] B01 Pure bitmask availability (SPEC 4).
- [x] B02 Naive booking baseline (SPEC 6).
- [x] B03 DB-correct booking (SPEC 6, 7, 8).

## Next
1. B04 Idempotency (SPEC 8)

## Known issues: none
## Known issues
- Same user, two simultaneous requests with different keys can both pass the overlap check. B04 covers retries of the same request only.

## Last session summary
- B03 done: portable SQL expiry, 10-char PNR, 409 handling, 3 retries, break-it verified.
