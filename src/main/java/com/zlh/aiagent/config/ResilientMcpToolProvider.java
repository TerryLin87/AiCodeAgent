package com.zlh.aiagent.config;

import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolExecutor;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.List;

/**
 * 弹性 MCP 工具提供者：MCP 服务未启动/重启时不再阻塞主服务启动。
 *
 * <p>首次使用才建立连接；失败后进入冷却期，冷却结束后自动重试。
 * 不可用期间返回空工具集，本地工具（知识库/文书）仍可正常使用。</p>
 */
@Slf4j
public class ResilientMcpToolProvider implements ToolProvider {

    private final String url;
    private final long retryIntervalMs;
    private final java.util.function.UnaryOperator<ToolExecutor> toolWrapper;

    private final Object lock = new Object();
    private volatile McpClient client;
    private volatile McpToolProvider delegate;
    private volatile long nextRetryAt = 0L;
    private volatile boolean closed = false;

    public ResilientMcpToolProvider(String url, long retryIntervalMs,
                                    java.util.function.UnaryOperator<ToolExecutor> toolWrapper) {
        this.url = url;
        this.retryIntervalMs = Math.max(5_000L, retryIntervalMs);
        this.toolWrapper = toolWrapper;
    }

    @Override
    public ToolProviderResult provideTools(ToolProviderRequest request) {
        McpToolProvider provider = ensureProvider();
        if (provider == null) {
            return ToolProviderResult.builder().build();
        }
        try {
            return provider.provideTools(request);
        } catch (Exception e) {
            log.warn("MCP 工具列表获取失败，进入 {}s 冷却: {}", retryIntervalMs / 1000, e.toString());
            invalidate();
            return ToolProviderResult.builder().build();
        }
    }

    public boolean isAvailable() {
        return delegate != null;
    }

    private McpToolProvider ensureProvider() {
        McpToolProvider current = delegate;
        if (current != null || closed) {
            return current;
        }
        if (System.currentTimeMillis() < nextRetryAt) {
            return null;
        }
        synchronized (lock) {
            if (delegate != null || closed) {
                return delegate;
            }
            if (System.currentTimeMillis() < nextRetryAt) {
                return null;
            }
            try {
                connect();
                log.info("MCP 连接成功: {}", url);
                return delegate;
            } catch (Exception e) {
                nextRetryAt = System.currentTimeMillis() + retryIntervalMs;
                log.warn("MCP 暂不可用（{}），{}s 后重试；期间仅使用本地工具。原因: {}",
                        url, retryIntervalMs / 1000, e.toString());
                return null;
            }
        }
    }

    private void connect() {
        StreamableHttpMcpTransport transport = new StreamableHttpMcpTransport.Builder()
                .url(url)
                .logRequests(true)
                .logResponses(true)
                .build();
        McpClient newClient = new DefaultMcpClient.Builder()
                .key("file-server")
                .transport(transport)
                .initializationTimeout(Duration.ofSeconds(10))
                .toolExecutionTimeout(Duration.ofSeconds(60))
                .build();
        McpToolProvider.Builder providerBuilder = McpToolProvider.builder()
                .mcpClients(List.of(newClient))
                .failIfOneServerFails(false);
        // 把 MCP 工具也纳入权限/预算/次数/超时/轨迹治理
        if (toolWrapper != null) {
            providerBuilder.toolWrapper(toolWrapper);
        }
        McpToolProvider newProvider = providerBuilder.build();
        this.client = newClient;
        this.delegate = newProvider;
    }

    private void invalidate() {
        delegate = null;
        nextRetryAt = System.currentTimeMillis() + retryIntervalMs;
        closeClient();
    }

    private void closeClient() {
        McpClient c = client;
        client = null;
        if (c != null) {
            try {
                c.close();
            } catch (Exception e) {
                log.debug("关闭 MCP 客户端失败: {}", e.getMessage());
            }
        }
    }

    @PreDestroy
    public void close() {
        closed = true;
        synchronized (lock) {
            delegate = null;
            closeClient();
        }
    }
}
