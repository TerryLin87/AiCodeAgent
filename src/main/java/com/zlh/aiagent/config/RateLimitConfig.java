package com.zlh.aiagent.config;

import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class RateLimitConfig {
    @Bean
    public RateLimiterRegistry rateLimiterRegistry() {
        RateLimiterConfig config = RateLimiterConfig.custom()
                .limitForPeriod(10)                     // 每周期 10 次
                .limitRefreshPeriod(Duration.ofSeconds(1))  // 1 秒一个周期
                .timeoutDuration(Duration.ZERO)         // 不等待，立即失败
                .build();
        return RateLimiterRegistry.of(config);
    }
}
