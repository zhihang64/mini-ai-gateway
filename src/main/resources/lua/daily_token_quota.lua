-- Daily Token Quota Pre-Check & Post-Deduction (Atomic via Redis Lua)
-- KEYS[1]: daily token usage key, e.g. gw:rl:tok:1:20261224
-- ARGV[1]: delta tokens (0 = pre-check only, >0 = deduct actual usage)
-- ARGV[2]: daily token limit
-- ARGV[3]: TTL in seconds (until end of day)
-- Returns: { allowed (1|0), remainingTokens }

local key = KEYS[1]
local delta = tonumber(ARGV[1])
local limit = tonumber(ARGV[2])
local ttl = tonumber(ARGV[3])

local used = tonumber(redis.call('GET', key) or '0')

if delta <= 0 then
    if used >= limit then
        return { 0, 0 }
    end
    return { 1, limit - used }
end

local updated = redis.call('INCRBY', key, delta)
if redis.call('TTL', key) < 0 then
    redis.call('EXPIRE', key, ttl)
end

local remaining = math.max(0, limit - updated)
return { 1, remaining }
