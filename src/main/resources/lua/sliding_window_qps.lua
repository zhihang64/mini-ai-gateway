-- Sliding Window QPS Rate Limiter (Atomic via Redis Lua + ZSET)
-- KEYS[1]: rate limit zset key, e.g. gw:rl:qps:1
-- ARGV[1]: current timestamp in milliseconds
-- ARGV[2]: window size in milliseconds (e.g. 1000)
-- ARGV[3]: max requests allowed in window (qpsLimit)
-- ARGV[4]: unique request member id (e.g. nowMs:uuid)
-- Returns: { allowed (1|0), remaining, retryAfterMs }

local key = KEYS[1]
local now = tonumber(ARGV[1])
local window = tonumber(ARGV[2])
local limit = tonumber(ARGV[3])
local member = ARGV[4]

-- 1. Evict entries older than sliding window start
redis.call('ZREMRANGEBYSCORE', key, 0, now - window)

-- 2. Count current requests inside [now - window, now]
local count = redis.call('ZCARD', key)
if count >= limit then
    local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
    local retryAfterMs = window
    if oldest and #oldest >= 2 then
        local oldestScore = tonumber(oldest[2])
        retryAfterMs = math.max(1, (oldestScore + window) - now)
    end
    return { 0, 0, retryAfterMs }
end

-- 3. Admit request and refresh key TTL to avoid orphan keys
redis.call('ZADD', key, now, member)
redis.call('PEXPIRE', key, window + 1000)

return { 1, limit - count - 1, 0 }
