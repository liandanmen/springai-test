-- 原子替换当前 token，并给"上一个 token"留出宽限期
-- KEYS[1] = auth:jwt:user:{userId}
-- ARGV[1] = 请求携带的 token
-- ARGV[2] = 本次新签发的 token
-- ARGV[3] = 会话 TTL（毫秒）
--
-- 返回值（字符串）：客户端接下来应该使用的 token
-- 返回 nil 表示 token 无效，调用方应拒绝请求
--
-- 为什么需要宽限期：
--   严格一次性轮换下，前端并发发 5 个请求都带 token=T 时，
--   第一个把 T 换成 T2，后面 4 个发现 T 已失效 → 401 → 被踢回登录页。
-- 为什么命中宽限期时不再轮换：
--   如果每次都轮换，T 只能撑过 2 次请求（current → prev → 丢失）。
--   这里让宽限期内的旧 token 直接复用当前 token，可以无限次通过。

local GRACE_MS = 60000

local current  = redis.call('GET', KEYS[1])
local prevKey  = KEYS[1] .. ':prev'
local previous = redis.call('GET', prevKey)

-- ① 携带的是当前 token：正常轮换，旧 token 降级为"上一代"
if current == ARGV[1] then
    redis.call('SET', prevKey, current, 'PX', GRACE_MS)
    redis.call('SET', KEYS[1], ARGV[2], 'PX', tonumber(ARGV[3]))
    return ARGV[2]
end

-- ② 携带的是宽限期内的旧 token：不轮换，直接告诉它当前该用哪个
if previous and previous == ARGV[1] then
    redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[3]))
    return current
end

-- ③ 过期或伪造
return false