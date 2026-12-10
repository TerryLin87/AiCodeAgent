package com.zlh.aiagent.service.common;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 单轮 Agent 执行预算：墙钟时间 + 可选工具次数。
 *
 * <p>预算耗尽后，后续工具调用直接返回提示语，促使模型基于已有信息收尾；
 * 主循环在返回前追加说明，避免“看起来正常、实际没有完成”的假成功。</p>
 */
@Slf4j
@Component
public class AgentRunBudget {

    @Value("${agent.run.max-duration-ms:180000}")
    private long maxDurationMs;

    /** 0 表示不额外限制，沿用 ToolCallGuard 的会话级上限。 */
    @Value("${agent.run.max-tool-calls:0}")
    private int maxToolCalls;

    private final Map<String, State> runs = new ConcurrentHashMap<>();

    public void start(String sessionId) {
        if (sessionId == null) return;
        runs.put(sessionId, new State(System.currentTimeMillis()));
    }

    /** 结束本轮并返回结果（同时清理状态）。 */
    public Result finish(String sessionId) {
        if (sessionId == null) return Result.OK;
        State s = runs.remove(sessionId);
        if (s == null) return Result.OK;
        return new Result(s.exhausted, s.reason, s.toolCalls.get(),
                System.currentTimeMillis() - s.startMs);
    }

    public boolean isExhausted(String sessionId) {
        State s = sessionId == null ? null : runs.get(sessionId);
        return s != null && s.exhausted;
    }

    /** 供工具切面在每次调用前检查；返回非 null 表示拒绝本次工具调用。 */
    public String checkBeforeTool(String sessionId, String toolName) {
        State s = sessionId == null ? null : runs.get(sessionId);
        if (s == null) return null;
        if (s.exhausted) {
            return exhaustedMessage(s);
        }
        long elapsed = System.currentTimeMillis() - s.startMs;
        if (maxDurationMs > 0 && elapsed > maxDurationMs) {
            s.markExhausted("本轮执行超过 " + (maxDurationMs / 1000) + " 秒");
            log.warn("会话 {} 执行预算耗尽（{}ms），拦截工具 {}", sessionId, elapsed, toolName);
            return exhaustedMessage(s);
        }
        if (maxToolCalls > 0 && s.toolCalls.incrementAndGet() > maxToolCalls) {
            s.markExhausted("本轮工具调用超过 " + maxToolCalls + " 次");
            log.warn("会话 {} 工具次数预算耗尽，拦截工具 {}", sessionId, toolName);
            return exhaustedMessage(s);
        }
        return null;
    }

    private String exhaustedMessage(State s) {
        return "[BUDGET_EXHAUSTED] " + s.reason
                + "。不要再调用工具，请立即基于已有信息给出最终答案，并说明未完成的部分。";
    }

    public record Result(boolean exhausted, String reason, int toolCalls, long durationMs) {
        public static final Result OK = new Result(false, "", 0, 0);
    }

    private static final class State {
        private final long startMs;
        private final AtomicInteger toolCalls = new AtomicInteger();
        private volatile boolean exhausted;
        private volatile String reason = "";

        private State(long startMs) {
            this.startMs = startMs;
        }

        private void markExhausted(String reason) {
            this.exhausted = true;
            if (this.reason == null || this.reason.isBlank()) {
                this.reason = reason;
            }
        }
    }
}
