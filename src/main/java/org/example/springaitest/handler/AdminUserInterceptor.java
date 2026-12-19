package org.example.springaitest.handler;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.example.springaitest.mapper.UserAccountMapper;
import org.example.springaitest.pojo.UserAccount;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;

/**
 * 管理接口权限拦截器：JWT 拦截器通过后再检查数据库里的角色与状态。
 * 每次请求查库，保证管理员被降级或禁用后立即生效。
 */
@Component
@RequiredArgsConstructor
public class AdminUserInterceptor implements HandlerInterceptor {

    private final UserAccountMapper userAccountMapper;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        Object userIdAttribute = request.getAttribute(JwtAuthenticationInterceptor.USER_ID_ATTRIBUTE);
        if (!(userIdAttribute instanceof Long userId)) {
            return reject(response, 401, "请先登录或登录已过期");
        }
        UserAccount account = userAccountMapper.selectById(userId);
        if (account == null
                || !"ADMIN".equalsIgnoreCase(account.getRole())
                || !"ACTIVE".equalsIgnoreCase(account.getStatus())) {
            return reject(response, 403, "需要管理员权限");
        }
        return true;
    }

    private boolean reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json");
        response.getWriter().write("{\"code\":0,\"msg\":\"" + message + "\",\"data\":null}");
        return false;
    }
}
