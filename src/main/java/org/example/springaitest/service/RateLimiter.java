package org.example.springaitest.service;

import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * 限流与配额。
 *
 * 两层：
 *   1. 每用户滑动窗口（{@link #acquire}）——防止单个用户刷爆
 *   2. 全局日配额（{@link #increaseDailyUsage}）——防止有人注册大量账号绕过第一层
 *
 * 两个脚本都是 Lua，保证"判断 + 记录"原子完成，不会因为并发而多放行。
 */
@Service
public class RateLimiter {

    private static final DefaultRedisScript<Long> SLIDING_WINDOW_SCRIPT;
    private static final DefaultRedisScript<Long> DAILY_QUOTA_SCRIPT;

    static {
        SLIDING_WINDOW_SCRIPT = new DefaultRedisScript<>();
        SLIDING_WINDOW_SCRIPT.setLocation(new ClassPathResource("RateChat.lua"));
        SLIDING_WINDOW_SCRIPT.setResultType(Long.class);

        DAILY_QUOTA_SCRIPT = new DefaultRedisScript<>();
        DAILY_QUOTA_SCRIPT.setLocation(new ClassPathResource("GlobalQuota.lua"));
        DAILY_QUOTA_SCRIPT.setResultType(Long.class);
    }

    private final StringRedisTemplate redisTemplate;

    public RateLimiter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * 尝试放行一次请求。
     *
     * @param scope        场景名（ask / search / upload / soup / chat），用来区分不同接口的额度
     * @param userId       用户ID
     * @param maxPerWindow 窗口内允许的请求数
     * @param windowMillis 窗口长度（毫秒）
     * @return 0 表示放行；大于 0 表示需要等待的秒数
     */
    public long acquire(String scope, Long userId, int maxPerWindow, long windowMillis) {
        Long waitMillis = redisTemplate.execute(SLIDING_WINDOW_SCRIPT,
                List.of("rate-limit:" + scope + ":user:" + userId),
                Long.toString(windowMillis),
                Integer.toString(maxPerWindow),
                UUID.randomUUID().toString());
        if (waitMillis == null) {
            throw new DataAccessResourceFailureException("限流器返回了空结果");
        }
        return (waitMillis + 999) / 1000;
    }

    /**
     * 全局日配额自增，返回本次请求后的当日累计用量。
     * key 里带日期，加上 24 小时过期，跨天自动归零。
     */
    public long increaseDailyUsage(String scope) {
        Long used = redisTemplate.execute(DAILY_QUOTA_SCRIPT,
                List.of("rate-limit:" + scope + ":daily:" + LocalDate.now()),
                Long.toString(24 * 60 * 60 * 1000L));
        if (used == null) {
            throw new DataAccessResourceFailureException("配额计数器返回了空结果");
        }
        return used;
    }

    /** 查询当日已用量，不会自增（给状态接口用） */
    public long dailyUsage(String scope) {
        String value = redisTemplate.opsForValue()
                .get("rate-limit:" + scope + ":daily:" + LocalDate.now());
        return value == null ? 0L : Long.parseLong(value);
    }
}