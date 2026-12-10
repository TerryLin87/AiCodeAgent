package com.zlh.aiagent.config;

import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Slf4j
@Configuration
@ConditionalOnProperty(name = "agent.mcp.enabled", havingValue = "true", matchIfMissing = false)
public class McpConfig {

    @Bean
    public McpClient fileMcpClient(
            @Value("${agent.mcp.url:http://localhost:8082/mcp}") String url) {
        log.info("连接 MCP Server: {}", url);
        StreamableHttpMcpTransport transport = new StreamableHttpMcpTransport.Builder()
                .url(url)
                .logRequests(true)
                .logResponses(true)
                .build();

        return new DefaultMcpClient.Builder()
                .key("file-server")
                .transport(transport)
                .build();
    }

    @Bean
    public McpToolProvider mcpToolProvider(McpClient fileMcpClient) {
        return McpToolProvider.builder()
                .mcpClients(List.of(fileMcpClient))
                .build();
    }
}