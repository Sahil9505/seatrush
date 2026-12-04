-- Loads a journey's seat masks and deterministic seat order into Redis atomically.
-- Invariant: write hash (KEYS[1]) first and order list (KEYS[2]) LAST so EXISTS(KEYS[2])
-- implies KEYS[1] is completely populated.
--
-- KEYS[1] = journey:{id}:seats  (hash: seatId -> decimal bitmask string)
-- KEYS[2] = journey:{id}:order  (list: seatIds in ascending order)
-- ARGV[1] = force ("0" = load only if KEYS[2] absent; "1" = replace existing keys)
-- ARGV[2..N] = alternating pairs: seatId, mask (already ordered by ascending seatId)
--
-- Returns:
--   number of seats loaded (0 if skipped because force=0 and order list exists)

local force = tonumber(ARGV[1]) or 0
if force == 0 and redis.call('EXISTS', KEYS[2]) == 1 then
    return 0
end

if force == 1 then
    redis.call('DEL', KEYS[1], KEYS[2])
else
    -- Clean up any partial hash if order list was absent before loading
    redis.call('DEL', KEYS[1])
end

local count = 0
if #ARGV >= 3 then
    -- Populate hash first
    for i = 2, #ARGV, 2 do
        local seatId = ARGV[i]
        local mask = tonumber(ARGV[i + 1]) or 0
        redis.call('HSET', KEYS[1], seatId, string.format('%d', mask))
        count = count + 1
    end
    -- Populate order list last
    for i = 2, #ARGV, 2 do
        redis.call('RPUSH', KEYS[2], ARGV[i])
    end
end

return count
