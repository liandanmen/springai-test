package org.example.springaitest.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 限流与配额配置。
 * 全部可以通过 application.yaml 或环境变量覆盖，调参不用改代码。
 *
 * 环境变量示例：
 *   RATE_LIMIT_ASK_PER_MINUTE=10
 *   RATE_LIMIT_GLOBAL_DAILY_LLM_CALLS=300
 */
@Component
@ConfigurationProperties(prefix = "springai.rate-limit")
@Data
public class RateLimitProperties {

    /** 知识库问答（含流式）每用户每分钟次数 */
    private int askPerMinute = 10;

    /** 知识库检索每用户每分钟次数（每次检索都会调 embedding，是花钱的） */
    private int searchPerMinute = 30;

    /** 文档上传每用户 10 分钟次数 */
    private int uploadPerTenMinutes = 5;

    /** 海龟汤判定每用户每分钟次数 */
    private int soupPerMinute = 20;

    /** AI 对话每用户每分钟次数 */
    private int chatPerMinute = 20;

    /** 全局每天允许的大模型/向量化调用总次数；<=0 表示不限制 */
    private int globalDailyLlmCalls = 300;
}