package com.zlh.aiagent.utils.aspect;

import com.zlh.aiagent.config.ToolSecurityProperties;
import com.zlh.aiagent.service.common.AgentRunBudget;
import com.zlh.aiagent.service.common.HitlConfirmationService;
import com.zlh.aiagent.service.common.ToolPermissionService;
import com.zlh.aiagent.tools.ToolCallGuard;
import com.zlh.aiagent.tools.ToolCallTrace;
import com.zlh.aiagent.utils.MdcContext;
import com.zlh.aiagent.utils.ReviewTrace;
import com.zlh.aiagent.utils.UserContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.*;

@Slf4j
@Aspect
@Component
public class ToolCallAspect {
    private final ToolCallGuard toolCallGuard;
    private final ToolPermissionService toolPermissionService;
    private final ToolSecurityProperties toolSecurityProperties;
    private final AgentRunBudget agentRunBudget;
    private final HitlConfirmationService hitlConfirmationService;
    private final ToolCallTrace toolCallTrace;
    private final MeterRegistry meterRegistry;
    private final ExecutorService toolExecutor;

    @Value("${agent.tool.max-return-chars:8000}")
    private int maxReturnChars;

    /** 工具入参落盘时的最大长度，超长即截断，避免整份文件内容灌爆日志。 */
    @Value("${agent.trace.tool.args-max-chars:500}")
    private int argMaxChars = 500;

    @Value("${agent.tool.timeout.readFile:10}")
    private long readFileTimeout;

    @Value("${agent.tool.timeout.searchCode:15}")
    private long searchCodeTimeout;

    @Value("${agent.tool.timeout.delegateToSubAgent:30}")
    private long delegateTimeout;

    /** 起草工具内部要再调一次大模型，默认 15s 不够 */
    @Value("${agent.tool.timeout.draftLegalDocument:120}")
    private long draftTimeout;

    /** 知识库检索含 embedding + Milvus 混合检索 */
    @Value("${agent.tool.timeout.searchFirmKnowledge:30}")
    private long knowledgeTimeout;

    @Value("${agent.tool.timeout.default:15}")
    private long defaultTimeout;

    public ToolCallAspect(ToolCallGuard toolCallGuard,
                          ToolPermissionService toolPermissionService,
                          ToolSecurityProperties toolSecurityProperties,
                          AgentRunBudget agentRunBudget,
                          HitlConfirmationService hitlConfirmationService,
                          ToolCallTrace toolCallTrace,
                          MeterRegistry meterRegistry) {
        this.toolCallGuard = toolCallGuard;
        this.toolPermissionService = toolPermissionService;
        this.toolSecurityProperties = toolSecurityProperties;
        this.agentRunBudget = agentRunBudget;
        this.hitlConfirmationService = hitlConfirmationService;
        this.toolCallTrace = toolCallTrace;
        this.meterRegistry = meterRegistry;
        this.toolExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "tool-executor");
            t.setDaemon(true);
            return t;
        });
    }

    @Around("@annotation(dev.langchain4j.agent.tool.Tool)")
    public Object guard(ProceedingJoinPoint pjp) {
        MethodSignature signature = (MethodSignature) pjp.getSignature();
        Method method = signature.getMethod();
        String toolName = method.getName();

        String sessionId = ToolCallGuard.getCurrentSession();

        // 0. 角色权限：未授权的工具直接拦截，不进入执行
        String denied = toolPermissionService.denyReason(toolName);
        if (denied != null) {
            return denied;
        }

        // 0.1 执行预算：超时/超次数后不再执行任何工具，迫使模型收尾
        String budgetDenied = agentRunBudget.checkBeforeTool(sessionId, toolName);
        if (budgetDenied != null) {
            return budgetDenied;
        }

        // 0.2 人工确认：高风险工具在交互式会话中需用户批准后才执行
        String argsJson = abbreviate(Arrays.toString(pjp.getArgs()), argMaxChars);
        String hitlBlocked = hitlConfirmationService.confirmIfNeeded(sessionId, toolName, argsJson);
        if (hitlBlocked != null) {
            log.info("工具被人工确认拦截: session={}, tool={}", sessionId, toolName);
            return hitlBlocked;
        }

        // 1. 前置：工具调用计数
        if (sessionId != null){
            if(!toolCallGuard.tryAcquire(sessionId, toolName)) {
                return "[系统提示] 工具调用次数已达上限，请基于已有信息给出最终答案。";
            }
            String sig = toolName + "#" + Arrays.deepHashCode(pjp.getArgs());
            if (!toolCallGuard.tryAcquireSameSignature(sessionId, sig)) {
                return "[系统提示] 检测到重复调用同一工具且参数相同，已中断。请基于已有信息给出最终答案。";
            }
        }

        // 2. 超时控制
        long timeoutSec = timeoutOf(toolName);
        long start = System.currentTimeMillis();
        Object result = null;
        // 快照父线程的 MDC 与追溯上下文，带进 tool-executor 子线程，
        // 否则子线程里的日志会丢 traceId、埋点也会被静默丢弃
        Map<String, String> mdcSnapshot = MdcContext.snapshot();
        Object traceCtx = ReviewTrace.captureCtx();
        // 用户/租户 ThreadLocal 同样不会跨线程；不传播会让知识库、文书等工具落到 default 租户
        Long userIdSnapshot = UserContext.getUserId();
        String usernameSnapshot = UserContext.getUsername();
        String roleSnapshot = UserContext.getRole();
        String tenantSnapshot = UserContext.getTenantId();
        try {
            Future<Object> future = toolExecutor.submit(() -> {
                MdcContext.restore(mdcSnapshot);
                ReviewTrace.restoreCtx(traceCtx);
                // 子线程看不到父线程的 ThreadLocal，必须显式传播会话上下文，
                // 否则工具体内 traced()/checkToolCall() 拿到的 sessionId 为 null，
                // 工具轨迹与工作记忆步骤状态将永远不被记录
                ToolCallGuard.setCurrentSession(sessionId);
                UserContext.set(userIdSnapshot, usernameSnapshot, roleSnapshot, tenantSnapshot);
                try {
                    return pjp.proceed();
                } catch (Throwable t) {
                    throw new ExecutionException(t);
                } finally {
                    ToolCallGuard.clearCurrentSession();
                    UserContext.clear();
                    ReviewTrace.releaseCtx();
                    MdcContext.clear();
                }
            });
            try {
                result = future.get(timeoutSec, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                log.warn("工具 {} 执行超时（{}s），session={}", toolName, timeoutSec, sessionId);
                return "[TOOL_ERROR] tool=" + toolName + " code=TIMEOUT timeout=" + timeoutSec
                        + "s message=超过时限未返回，请简化查询或稍后重试。";
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                log.error("工具 {} 执行异常", toolName, cause);
                return "[TOOL_ERROR] tool=" + toolName + " code=EXECUTION message=" + safeMessage(cause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "[TOOL_ERROR] tool=" + toolName + " code=INTERRUPTED message=执行被中断。";
            }
        } finally {
            long cost = System.currentTimeMillis() - start;
            String status = classifyResult(result);
            try {
                Counter.builder("agent.tool.calls")
                        .description("Agent 工具调用次数")
                        .tags("tool", toolName, "status", status)
                        .register(meterRegistry)
                        .increment();
            } catch (Exception e) {
                log.debug("工具指标记录失败: {}", e.getMessage());
            }
            log.info("工具调用: session={}, tool={}, cost={}ms, status={}", sessionId, toolName, cost, status);
            // 本地工具统一写轨迹：供 toolCalls 返回、计划步骤回填与排障使用
            if (sessionId != null) {
                toolCallTrace.record(sessionId, ToolCallTrace.Record.builder()
                        .toolName(toolName)
                        .arguments(argsJson)
                        .resultSummary(abbreviate(result == null ? "" : String.valueOf(result), 200))
                        .success("OK".equals(status))
                        .costMs(cost)
                        .timestamp(LocalDateTime.now())
                        .build());
            }
            // 结构化落盘：入参 + 返回摘要，便于事后复盘每一次工具调用
            ReviewTrace.event("tool_call", "tool", toolName, "session", sessionId,
                    "costMs", cost, "args", argsJson,
                    "result", result == null ? "" : abbreviate(String.valueOf(result), 200));
        }

        // 3. 后置：返回内容截断
        if (result instanceof String s) {
            if (s.length() > maxReturnChars) {
                return s.substring(0, maxReturnChars) + "\n... (内容已截断，共 " + s.length() + " 字符)";
            }
        }
        return result;
    }

    private long timeoutOf(String toolName) {
        Long override = toolSecurityProperties.getTimeouts().get(toolName);
        if (override != null) {
            return override;
        }
        return switch (toolName) {
            case "readFile" -> readFileTimeout;
            case "searchCode" -> searchCodeTimeout;
            case "delegateToSubAgent" -> delegateTimeout;
            case "draftLegalDocument" -> draftTimeout;
            case "searchFirmKnowledge" -> knowledgeTimeout;
            default -> defaultTimeout;
        };
    }

    private static String classifyResult(Object result) {
        if (!(result instanceof String s)) {
            return "OK";
        }
        if (s.startsWith("[TOOL_ERROR")) {
            return "ERROR";
        }
        if (s.startsWith("[BUDGET_EXHAUSTED")) {
            return "BUDGET";
        }
        if (s.startsWith("[权限不足")) {
            return "DENIED";
        }
        return "OK";
    }

    private String safeMessage(Throwable t) {
        String msg = t.getMessage();
        if (msg == null) return t.getClass().getSimpleName();
        return msg.length() > 500 ? msg.substring(0, 500) + "..." : msg;
    }

    /** 截断长文本，null 安全。 */
    private static String abbreviate(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) + "…(共 " + s.length() + " 字符)" : s;
    }

    @PreDestroy
    public void destroy() {
        log.info("Shutting down ToolCallAspect executor");
        toolExecutor.shutdown();
        try {
            if (!toolExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                toolExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            toolExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
