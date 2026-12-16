package org.example.springaitest.handler;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.example.springaitest.properties.RateLimitProperties;
import org.example.springaitest.service.RateLimiter;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * 限流拦截器：按"接口"给不同额度。
 *
 * 为什么不是一刀切 20 次/分钟：
 *   上传文件要调 embedding、检索也要调 embedding、问答还要调大模型，
 *   三者成本差一个数量级，用同一个阈值不是太松就是太严。
 *
 * 为什么拦截器挂在 /api/** 上按 URI 查规则：
 *   新增接口只要在 rules 里加一行，不用改 Spring MVC 的注册顺序。
 */
@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private static final long MINUTE = 60_000L;
    private static final long TEN_MINUTES = 10 * MINUTE;

    /** 一条限流规则：场景名、窗口内上限、窗口长度、超限提示 */
    private record Rule(String scope, int max, long windowMillis, String message) {
    }

    private final RateLimiter rateLimiter;
    private final RateLimitProperties properties;
    private final Map<String, Rule> rules;

    public RateLimitInterceptor(RateLimiter rateLimiter, RateLimitProperties properties) {
        this.rateLimiter = rateLimiter;
        this.properties = properties;

        Map<String, Rule> map = new HashMap<>();
        map.put("/api/ai/chat",
                new Rule("chat", properties.getChatPerMinute(), MINUTE, "AI 对话太频繁，请稍后再试"));
        map.put("/api/kb/ask",
                new Rule("ask", properties.getAskPerMinute(), MINUTE, "知识库问答太频繁，请稍后再试"));
        map.put("/api/kb/ask/stream",
                new Rule("ask", properties.getAskPerMinute(), MINUTE, "知识库问答太频繁，请稍后再试"));
        map.put("/api/kb/search",
                new Rule("search", properties.getSearchPerMinute(), MINUTE, "检索太频繁，请稍后再试"));
        map.put("/api/kb/index",
                new Rule("search", properties.getSearchPerMinute(), MINUTE, "索引太频繁，请稍后再试"));
        map.put("/api/kb/upload",
                new Rule("upload", properties.getUploadPerTenMinutes(), TEN_MINUTES, "上传太频繁，请稍后再试"));
        map.put("/api/soup/guess",
                new Rule("soup", properties.getSoupPerMinute(), MINUTE, "判定太频繁，请稍后再试"));
        this.rules = Map.copyOf(map);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {

        // 只限流 POST（GET 类是查询，成本很低）
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        Rule rule = rules.get(request.getRequestURI());
        if (rule == null) {
            return true;
        }

        Object userIdAttribute = request.getAttribute(JwtAuthenticationInterceptor.USER_ID_ATTRIBUTE);
        if (!(userIdAttribute instanceof Long userId)) {
            return reject(response, 401, "请先登录或登录已过期");
        }

        try {
            // 第一层：全局日配额。放在前面，先挡住"注册一堆账号"这种绕过手段。
            // <=0 表示不限制（本地开发时方便）
            if (properties.getGlobalDailyLlmCalls() > 0) {
                long used = rateLimiter.increaseDailyUsage("llm");
                if (used > properties.getGlobalDailyLlmCalls()) {
                    response.setHeader("Retry-After", "3600");
                    return reject(response, 429,
                            "今日全站 AI 调用额度已用完（上限 " + properties.getGlobalDailyLlmCalls() + " 次），请明天再来");
                }
            }

            // 第二层：每用户滑动窗口
            long retryAfterSeconds = rateLimiter.acquire(
                    rule.scope(), userId, rule.max(), rule.windowMillis());
            if (retryAfterSeconds == 0) {
                return true;
            }
            response.setHeader("Retry-After", Long.toString(retryAfterSeconds));
            return reject(response, 429,
                    rule.message() + "（" + retryAfterSeconds + " 秒后可再试）");

        } catch (DataAccessException exception) {
            // Fail closed：Redis 挂了不能等于"限流失效"，否则一次故障就可能刷爆额度
            return reject(response, 503, "限流服务暂不可用，请稍后重试");
        }
    }

    private boolean reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json");
        response.getWriter().write("{\"code\":0,\"msg\":\"" + message + "\",\"data\":null}");
        return false;
    }
}