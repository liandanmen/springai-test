package org.example.springaitest.config;


import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.example.springaitest.handler.AdminUserInterceptor;
import org.example.springaitest.handler.JwtAuthenticationInterceptor;
import org.example.springaitest.handler.RateLimitInterceptor;



@Configuration
public class WebConfiguration implements WebMvcConfigurer {
    private final JwtAuthenticationInterceptor jwtAuthenticationInterceptor;
    private final RateLimitInterceptor rateLimitInterceptor;
    private final AdminUserInterceptor adminUserInterceptor;

    /**
     * 允许跨域的来源，逗号分隔。
     * 本地开发默认 http://localhost:5173；部署时用环境变量 CORS_ALLOWED_ORIGINS 覆盖，
     * 例如 CORS_ALLOWED_ORIGINS=http://192.168.88.128:8080。
     * 前端经 Nginx 反向代理与后端同源时，其实不会触发跨域，
     * 但浏览器发 POST 仍会带 Origin 头，所以这个来源必须在白名单里。
     */
    @Value("${app.cors.allowed-origins:http://localhost:5173}")
    private String[] allowedOrigins;

    public WebConfiguration(JwtAuthenticationInterceptor jwtAuthenticationInterceptor,
                            RateLimitInterceptor rateLimitInterceptor,
                            AdminUserInterceptor adminUserInterceptor) {
        this.jwtAuthenticationInterceptor = jwtAuthenticationInterceptor;
        this.rateLimitInterceptor = rateLimitInterceptor;
        this.adminUserInterceptor = adminUserInterceptor;
    }

    @Override
    public void addInterceptors(org.springframework.web.servlet.config.annotation.InterceptorRegistry registry) {
        registry.addInterceptor(jwtAuthenticationInterceptor).addPathPatterns("/api/**").order(0);
        // 限流要读 userId（JWT 拦截器放进去的），所以必须排在 order 0 之后。
        // 具体哪个接口限多少，在 RateLimitInterceptor 的 rules 表里配。
        registry.addInterceptor(rateLimitInterceptor).addPathPatterns("/api/**").order(1);
        // 管理员接口：JWT 通过后再查数据库角色，必须排在 order 0 之后
        registry.addInterceptor(adminUserInterceptor)
                .addPathPatterns("/api/admin/**")
                .order(2);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                // 用 allowedOriginPatterns 而不是 allowedOrigins：
                // allowCredentials(true) 时 allowedOrigins("*") 会抛异常，patterns 才支持通配
                .allowedOriginPatterns(allowedOrigins)
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("Authorization", "Retry-After")
                .allowCredentials(true);
    }



}
