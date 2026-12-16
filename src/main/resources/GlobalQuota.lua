-- 全局日配额计数器（跨用户，防止有人注册一堆账号绕过每用户限流）
-- KEYS[1] = rate-limit:{场景}:daily:{日期}
-- ARGV[1] = 过期时间（毫秒）
--
-- 返回本次请求后的累计值；调用方拿它和上限比较
-- INCR 和 PEXPIRE 必须在同一个脚本里，否则进程在两者之间崩溃会留下永不过期的 key

local used = redis.call('INCR', KEYS[1])
if used == 1 then
    redis.call('PEXPIRE', KEYS[1], ARGV[1])
end
return used