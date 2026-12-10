package com.zlh.aiagent.config;

import com.zlh.aiagent.service.code.CallRelationService;
import com.zlh.aiagent.service.common.SessionManager;
import com.zlh.aiagent.service.common.WorkingMemoryService;
import com.zlh.aiagent.utils.health.AgentSessionHealthIndicator;
import com.zlh.aiagent.utils.health.CallRelationHealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 业务健康检查注册。
 *
 * <p>DeepSeek / Milvus / Lucene 已有独立 {@code @Component}，
 * 这里补充业务级检查。
 */
@Configuration
public class HealthConfig {

    @Bean
    public CallRelationHealthIndicator callRelationHealthIndicator(
            CallRelationService callRelationService) {
        return new CallRelationHealthIndicator(callRelationService);
    }

    @Bean
    public AgentSessionHealthIndicator agentSessionHealthIndicator(
            SessionManager sessionManager,
            WorkingMemoryService workingMemoryService) {
        return new AgentSessionHealthIndicator(sessionManager, workingMemoryService);
    }
}