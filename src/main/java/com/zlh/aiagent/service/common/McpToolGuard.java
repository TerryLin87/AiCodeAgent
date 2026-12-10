package com.zlh.aiagent.service.common;

import com.zlh.aiagent.config.ToolSecurityProperties;
import com.zlh.aiagent.tools.ToolCallGuard;
import com.zlh.aiagent.tools.ToolCallTrace;
import com.zlh.aiagent.utils.ReviewTrace;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.service.tool.ToolExecutor;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * MCP 工具的统一治理包装：权限、预算、次数/重复守卫、超时、轨迹与指标。
 *
 * <p>MCP 工具由 {@code McpToolProvider} 直接执行，不经过 {@code ToolCallAspect}，
 * 因此必须在 ToolExecutor 层再包一层，否则权限、预算、15 次上限对 MCP 工具全部失效。</p>
 */
@Slf4j
@Component
public class McpToolGuard {

    private static final String TOOL_LIMIT_MESSAGE =
            "[系统提示] 工具调用次数已达上限，请基于已有信息给出最终答案。";
    private static final String REPEAT_MESSAGE =
            "[系统提示] 检测到重复调用同一工具且参数相同，已中断。请基于已有信息给出最终答案。";

    private final ToolPermissionService toolPermissionService;
    private final AgentRunBudget agentRunBudget;
    private final HitlConfirmationService hitlConfirmationService;
    private final ToolCallGuard toolCallGuard;
    private final ToolCallTrace toolCallTrace;
    private final ToolSecurityProperties properties;
    private final MeterRegistry meterRegistry;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "mcp-tool-executor");
        t.setDaemon(true);
        return t;
    });

    @Value("${agent.tool.max-return-chars:8000}")
    private int maxReturnChars;

    public McpToolGuard(ToolPermissionService toolPermissionService,
                        AgentRunBudget agentRunBudget,
                        HitlConfirmationService hitlConfirmationService,
                        ToolCallGuard toolCallGuard,
                        ToolCallTrace toolCallTrace,
                        ToolSecurityProperties properties,
                        MeterRegistry meterRegistry) {
        this.toolPermissionService = toolPermissionService;
        this.agentRunBudget = agentRunBudget;
        this.hitlConfirmationService = hitlConfirmationService;
        this.toolCallGuard = toolCallGuard;
        this.toolCallTrace = toolCallTrace;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
    }

    public ToolExecutor wrap(ToolExecutor delegate) {
        return (request, memoryId) -> executeGuarded(delegate, request, memoryId);
    }

    private String executeGuarded(ToolExecutor delegate, ToolExecutionRequest request, Object memoryId) {
        String toolName = request.name() == null ? "unknown" : request.name();
        String sessionId = ToolCallGuard.getCurrentSession();
        // MCP 工具在模型回调线程执行，ThreadLocal 会话可能丢失；
        // memoryId 即 AiServices 的 chatMemoryId（本系统就是 sessionId），用它兜底。
        if (sessionId == null && memoryId != null) {
            sessionId = String.valueOf(memoryId);
        }

        String denied = toolPermissionService.denyReason(toolName);
        if (denied != null) {
            return denied;
        }
        String budgetDenied = agentRunBudget.checkBeforeTool(sessionId, toolName);
        if (budgetDenied != null) {
            return budgetDenied;
        }
        String hitlBlocked = hitlConfirmationService.confirmIfNeeded(
                sessionId, toolName, abbreviate(request.arguments(), 500));
        if (hitlBlocked != null) {
            log.info("MCP 工具被人工确认拦截: session={}, tool={}", sessionId, toolName);
            return hitlBlocked;
        }
        if (sessionId != null) {
            if (!toolCallGuard.tryAcquire(sessionId, toolName)) {
                return TOOL_LIMIT_MESSAGE;
            }
            String sig = toolName + "#" + request.arguments();
            if (!toolCallGuard.tryAcquireSameSignature(sessionId, sig)) {
                return REPEAT_MESSAGE;
            }
        }

        long timeoutSec = timeoutOf(toolName);
        long start = System.currentTimeMillis();
        String result;
        try {
            Future<String> future = executor.submit(() -> delegate.execute(request, memoryId));
            result = future.get(timeoutSec, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            result = "[TOOL_ERROR] tool=" + toolName + " code=TIMEOUT timeout=" + timeoutSec
                    + "s message=超过时限未返回，请简化查询或稍后重试。";
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            result = "[TOOL_ERROR] tool=" + toolName + " code=EXECUTION message=" + safeMessage(cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result = "[TOOL_ERROR] tool=" + toolName + " code=INTERRUPTED message=执行被中断。";
        } catch (Exception e) {
            result = "[TOOL_ERROR] tool=" + toolName + " code=EXECUTION message=" + safeMessage(e);
        }

        long cost = System.currentTimeMillis() - start;
        if (result != null && result.length() > maxReturnChars) {
            result = result.substring(0, maxReturnChars)
                    + "\n... (内容已截断，共 " + result.length() + " 字符)";
        }

        String status = classifyResult(result);
        try {
            Counter.builder("agent.tool.calls")
                    .description("Agent 工具调用次数")
                    .tags("tool", toolName, "status", status)
                    .register(meterRegistry)
                    .increment();
        } catch (Exception ignore) {
            // 指标失败不影响工具结果
        }
        if (sessionId != null) {
            toolCallTrace.record(sessionId, ToolCallTrace.Record.builder()
                    .toolName(toolName)
                    .arguments(abbreviate(request.arguments(), 500))
                    .resultSummary(abbreviate(result, 200))
                    .success(!"ERROR".equals(status) && !"BUDGET".equals(status))
                    .costMs(cost)
                    .timestamp(LocalDateTime.now())
                    .build());
        }
        ReviewTrace.event("tool_call", "tool", toolName, "session", sessionId,
                "costMs", cost, "args", abbreviate(request.arguments(), 500),
                "result", abbreviate(result, 200), "via", "mcp");
        log.info("MCP 工具调用: session={}, tool={}, cost={}ms, status={}", sessionId, toolName, cost, status);
        return result;
    }

    private long timeoutOf(String toolName) {
        Long override = properties.getTimeouts().get(toolName);
        if (override != null) {
            return override;
        }
        long def = properties.getMcpTimeoutSeconds();
        return def > 0 ? def : 60L;
    }

    private static String classifyResult(String result) {
        if (result == null) return "OK";
        if (result.startsWith("[TOOL_ERROR")) return "ERROR";
        if (result.startsWith("[BUDGET_EXHAUSTED")) return "BUDGET";
        if (result.startsWith("[权限不足")) return "DENIED";
        return "OK";
    }

    private static String safeMessage(Throwable t) {
        if (t == null) return "unknown";
        String msg = t.getMessage();
        if (msg == null) msg = t.getClass().getSimpleName();
        return msg.length() > 500 ? msg.substring(0, 500) + "..." : msg;
    }

    private static String abbreviate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
