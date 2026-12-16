-- 滑动窗口限流：用有序集合记录每次请求的时间戳
-- KEYS[1] = rate-limit:{场景}:user:{userId}
-- ARGV[1] = 窗口长度（毫秒）
-- ARGV[2] = 窗口内允许的最大请求数
-- ARGV[3] = 本次请求的唯一标识（UUID，防止同一毫秒的两次请求互相覆盖）
--
-- 返回 0  表示放行（已记录本次请求）
-- 返回 >0 表示超限，数值为"还需要等待多少毫秒"
--
-- 为什么用滑动窗口而不是固定窗口（比如"每分钟重置一次"）：
--   固定窗口在窗口交界处会出现双倍突发——第 59 秒发 20 次、第 61 秒再发 20 次，
--   实际是 2 秒内 40 次。滑动窗口没有这个边界问题。

local time   = redis.call('TIME')
local now    = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
local window = tonumber(ARGV[1])

-- 1. 清掉窗口外的旧记录
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - window)

-- 2. 统计窗口内已有多少条
if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[2]) then
    local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
    -- 最早那条记录滑出窗口后就能再请求，所以要等的时间 = 它 + 窗口 - 现在
    return math.max(1, tonumber(oldest[2]) + window - now)
end

-- 3. 记录本次请求
redis.call('ZADD', KEYS[1], now, ARGV[3])
redis.call('PEXPIRE', KEYS[1], window)
return 0