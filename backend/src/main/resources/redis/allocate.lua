-- Atomically allocates the lowest-order free seat matching reqMask for a journey.
-- Invariant: 1 <= reqMask <= 0x7FFFFFFF (at most 31 segments, so sign bit 31 is always 0).
--
-- KEYS[1] = journey:{id}:seats  (hash: seatId -> decimal bitmask string)
-- KEYS[2] = journey:{id}:order  (list: seatIds in ascending order; presence marks journey loaded)
-- ARGV[1] = reqMask (decimal integer string)
-- ARGV[2] = comma-separated excluded seatIds (may be empty)
--
-- Returns:
--   seatId (>= 0) on success, with updated mask stored via string.format("%d", ...)
--   -1 if no non-excluded seat fits reqMask
--   -2 if KEYS[2] does not exist (NOT_LOADED)

if redis.call('EXISTS', KEYS[2]) == 0 then
    return -2
end

local req = tonumber(ARGV[1])
local excluded = {}
if ARGV[2] ~= nil and ARGV[2] ~= '' then
    for id in string.gmatch(ARGV[2], '([^,]+)') do
        excluded[id] = true
    end
end

local order = redis.call('LRANGE', KEYS[2], 0, -1)
for _, seatId in ipairs(order) do
    if not excluded[seatId] then
        local raw = redis.call('HGET', KEYS[1], seatId)
        local mask = raw and tonumber(raw) or 0
        if bit.band(mask, req) == 0 then
            local updated = bit.bor(mask, req)
            redis.call('HSET', KEYS[1], seatId, string.format('%d', updated))
            return tonumber(seatId)
        end
    end
end

return -1
