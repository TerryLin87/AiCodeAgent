package com.zlh.aiagent.config;

import com.zlh.aiagent.service.common.McpToolGuard;
import dev.langchain4j.service.tool.ToolProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Slf4j
@Configuration
@ConditionalOnProperty(name = "agent.mcp.enabled", havingValue = "true", matchIfMissing = false)
public class McpConfig {

    /**
     * 弹性 MCP Provider：启动时不连接，首次使用才建连；MCP 掉线/重启自动重试，
     * 不可用期间降级为仅本地工具，不再拖垮主服务启动。
     */
    @Bean
    public ToolProvider mcpToolProvider(
            @Value("${agent.mcp.url:http://localhost:8082/mcp}") String url,
            @Value("${agent.mcp.retry-interval-ms:30000}") long retryIntervalMs,
            McpToolGuard mcpToolGuard) {
        log.info("注册弹性 MCP 工具提供者: {}（首次使用建连，失败间隔 {}ms 重试）", url, retryIntervalMs);
        return new ResilientMcpToolProvider(url, retryIntervalMs, mcpToolGuard::wrap);
    }
}
