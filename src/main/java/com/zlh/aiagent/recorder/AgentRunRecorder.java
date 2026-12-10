package com.zlh.aiagent.recorder;

import com.zlh.aiagent.data.entity.AgentRun;
import com.zlh.aiagent.jpa.AgentRunRepository;
import com.zlh.aiagent.utils.MdcContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Agent 运行记录：落库 + Prometheus 指标。
 *
 * <p>指标只带低基数标签（domain/status/route），避免 sessionId 撑爆时序列。</p>
 */
@Slf4j
@Service
public class AgentRunRecorder {

    private final AgentRunRepository repository;
    private final MeterRegistry meterRegistry;

    /**
     * 运行记录写库不能阻塞对话收尾：单线程 + 有界队列，队列满则丢弃（指标与日志仍保留）。
     */
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1000),
            r -> {
                Thread t = new Thread(r, "agent-run-writer");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardPolicy());

    public AgentRunRecorder(AgentRunRepository repository, MeterRegistry meterRegistry) {
        this.repository = repository;
        this.meterRegistry = meterRegistry;
    }

    public void record(String sessionId, String userId, String tenantId, String domain,
                       String route, String question, int toolCalls, long durationMs,
                       String status, boolean budgetExhausted, String errorMessage) {
        String safeDomain = blankTo(domain, "unknown");
        String safeStatus = blankTo(status, "UNKNOWN");
        String safeRoute = routeTag(route);

        AgentRun run = new AgentRun();
        run.setRunId(UUID.randomUUID().toString());
        run.setSessionId(sessionId);
        run.setUserId(userId);
        run.setTenantId(tenantId);
        run.setDomain(safeDomain);
        run.setRoute(route);
        run.setQuestion(truncate(question, 2000));
        run.setToolCalls(toolCalls);
        run.setDurationMs(durationMs);
        run.setStatus(safeStatus);
        run.setBudgetExhausted(budgetExhausted);
        run.setErrorMessage(truncate(errorMessage, 2000));
        run.setTraceId(MdcContext.traceId());
        run.setCreatedAt(LocalDateTime.now());

        writer.execute(() -> {
            try {
                repository.save(run);
            } catch (Exception e) {
                log.warn("Agent 运行记录落库失败: {}", e.getMessage());
            }
        });

        try {
            Counter.builder("agent.runs")
                    .description("Agent 运行次数")
                    .tags("domain", safeDomain, "status", safeStatus,
                            "route", safeRoute, "budget", String.valueOf(budgetExhausted))
                    .register(meterRegistry)
                    .increment();
            Timer.builder("agent.run.duration")
                    .description("Agent 单轮执行耗时")
                    .tags("domain", safeDomain, "status", safeStatus)
                    .register(meterRegistry)
                    .record(Math.max(0, durationMs), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.debug("Agent 指标记录失败: {}", e.getMessage());
        }

        log.info("[AGENT_RUN] runId={} session={} user={} tenant={} domain={} route={} status={} "
                        + "tools={} duration={}ms budget={}",
                run.getRunId(), sessionId, userId, tenantId, safeDomain, route,
                safeStatus, toolCalls, durationMs, budgetExhausted);
    }

    @PreDestroy
    public void shutdown() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) {
                writer.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writer.shutdownNow();
        }
    }

    private static String routeTag(String route) {
        if (route == null || route.isBlank()) return "unknown";
        String tag = route.replace(':', '_').replace(' ', '_');
        return tag.length() > 60 ? tag.substring(0, 60) : tag;
    }

    private static String blankTo(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s;
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
