package com.zlh.aiagent.utils.aspect;

import com.zlh.aiagent.tools.ToolCallGuard;
import com.zlh.aiagent.utils.MdcContext;
import com.zlh.aiagent.utils.ReviewTrace;
import com.zlh.aiagent.utils.UserContext;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.*;

@Slf4j
@Aspect
@Component
public class ToolCallAspect {
    private final ToolCallGuard toolCallGuard;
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

    public ToolCallAspect(ToolCallGuard toolCallGuard) {
        this.toolCallGuard = toolCallGuard;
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
        String argsJson = abbreviate(Arrays.toString(pjp.getArgs()), argMaxChars);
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
                return "[工具执行超时] " + toolName + " 超过 " + timeoutSec + " 秒未返回，请简化查询或重试。";
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                log.error("工具 {} 执行异常", toolName, cause);
                return "[工具执行失败] " + toolName + ": " + safeMessage(cause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "[工具执行中断] " + toolName;
            }
        } finally {
            long cost = System.currentTimeMillis() - start;
            log.info("工具调用: session={}, tool={}, cost={}ms", sessionId, toolName, cost);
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
        return switch (toolName) {
            case "readFile" -> readFileTimeout;
            case "searchCode" -> searchCodeTimeout;
            case "delegateToSubAgent" -> delegateTimeout;
            case "draftLegalDocument" -> draftTimeout;
            case "searchFirmKnowledge" -> knowledgeTimeout;
            default -> defaultTimeout;
        };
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
