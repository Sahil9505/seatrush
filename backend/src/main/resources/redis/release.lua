-- Idempotently clears reqMask bits from a seat's mask in Redis.
-- Invariant: 1 <= reqMask <= 0x7FFFFFFF (at most 31 segments, so bit 31 remains 0).
--
-- KEYS[1] = journey:{id}:seats  (hash: seatId -> decimal bitmask string)
-- ARGV[1] = seatId
-- ARGV[2] = reqMask (decimal integer string)
--
-- Returns:
--   1 if the seat entry existed and was updated
--   0 if the seat/hash entry does not exist (no-op, idempotent)

local raw = redis.call('HGET', KEYS[1], ARGV[1])
if not raw then
    return 0
end

local mask = tonumber(raw)
local req = tonumber(ARGV[2])
local updated = bit.band(mask, bit.bnot(req))
redis.call('HSET', KEYS[1], ARGV[1], string.format('%d', updated))
return 1
