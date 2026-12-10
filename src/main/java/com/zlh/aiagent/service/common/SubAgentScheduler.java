package com.zlh.aiagent.service.common;

import com.zlh.aiagent.config.DomainConfig;
import com.zlh.aiagent.data.common.subagent.SubAgentResult;
import com.zlh.aiagent.instances.subagent.ISubAgent;
import com.zlh.aiagent.tools.ToolCallGuard;
import com.zlh.aiagent.utils.MdcContext;
import com.zlh.aiagent.utils.ReviewTrace;
import com.zlh.aiagent.utils.UserContext;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 子 Agent 调度器。
 */
@Slf4j
@Component
public class SubAgentScheduler {

    private final Map<String, ISubAgent> agents = new LinkedHashMap<>();

    @Autowired(required = false)
    private List<ISubAgent> agentList;

    @Autowired
    private SubAgentRoutingService routingService;

    @Autowired
    private DomainConfig domainConfig;

    /** 并行委托的总超时；须小于 ToolCallAspect 给 delegateMultipleSubAgents 的工具超时。 */
    @Value("${agent.subagent.parallel-timeout-ms:170000}")
    private long parallelTimeoutMs;

    private final ExecutorService parallelExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "subagent-parallel");
        t.setDaemon(true);
        return t;
    });

    /** 一次并行委托的输入。 */
    public record ParallelTask(String agentName, String task) {
    }

    /** 并行委托的单路结果；顺序与输入一致，便于调用方按任务汇总。 */
    public record ParallelResult(String agentName, String task, SubAgentResult result) {
    }

    @PostConstruct
    public void init() {
        if (agentList == null) {
            agentList = java.util.Collections.emptyList();
        }

        String currentDomain = domainConfig.getName();
        for (ISubAgent agent : agentList) {
            // 只注册"通用"或"匹配当前领域"的子 Agent
            if (agent.getDomain() == null || agent.getDomain().equals(currentDomain)) {
                agents.put(agent.getName(), agent);
                String firstLine = agent.getCapability().split("\n")[0];
                log.info("注册子 Agent: {} - {}", agent.getName(), firstLine);
            } else {
                log.debug("跳过子 Agent: {}（领域 {} 不匹配当前 {}）",
                        agent.getName(), agent.getDomain(), currentDomain);
            }
        }
        log.info("领域={}, 共注册 {} 个子 Agent: {}",
                currentDomain, agents.size(), agents.keySet());
    }

    /**
     * 委托任务给指定的子 Agent（显式指名）。
     */
    public SubAgentResult delegate(String agentName, String task, Map<String, Object> context) {
        ISubAgent agent = agents.get(agentName);
        if (agent == null) {
            log.warn("子 Agent 不存在：{}，可用列表: {}", agentName, agents.keySet());
            return SubAgentResult.failure("子 Agent 不存在：" + agentName, 0);
        }

        log.info("显式委托任务给 {}: {}", agentName, truncate(task, 120));
        long startTime = System.currentTimeMillis();

        try {
            SubAgentResult result = agent.execute(task, context != null ? context : new java.util.HashMap<>());
            log.info("{} 执行完成, 耗时: {}ms, 成功: {}",
                    agentName, result.getExecutionTimeMs(), result.isSuccess());
            return result;
        } catch (Exception e) {
            log.error("子 Agent 执行异常", e);
            return SubAgentResult.failure("执行异常: " + e.getMessage(),
                    System.currentTimeMillis() - startTime);
        }
    }

    /**
     * 自动路由到合适的子 Agent。
     */
    public SubAgentResult delegateAuto(String task, Map<String, Object> context) {
        log.info("自动路由任务：{}", truncate(task, 120));
        return routingService.routeAndExecute(task, context);
    }

    /**
     * 并行执行多个互不依赖的子 Agent 任务，总耗时受 parallelTimeoutMs 限制。
     *
     * <p>每个任务在独立线程恢复父线程的 traceId / 用户 / 租户 / 会话上下文，
     * 避免知识库检索落到 default 租户。单路失败不影响其他路；超时未完成的任务
     * 以失败结果返回，由主 Agent 决定是否基于部分结果继续。</p>
     */
    public List<ParallelResult> delegateParallel(List<ParallelTask> tasks) {
        if (tasks == null || tasks.isEmpty()) {
            return List.of();
        }

        Long userId = UserContext.getUserId();
        String username = UserContext.getUsername();
        String role = UserContext.getRole();
        String tenantId = UserContext.getTenantId();
        String sessionId = ToolCallGuard.getCurrentSession();
        Map<String, String> mdcSnapshot = MdcContext.snapshot();
        Object traceCtx = ReviewTrace.captureCtx();

        List<Callable<ParallelResult>> callables = new ArrayList<>(tasks.size());
        for (ParallelTask task : tasks) {
            callables.add(() -> {
                MdcContext.restore(mdcSnapshot);
                ReviewTrace.restoreCtx(traceCtx);
                UserContext.set(userId, username, role, tenantId);
                if (sessionId != null) {
                    ToolCallGuard.setCurrentSession(sessionId);
                }
                try {
                    Map<String, Object> context = new HashMap<>();
                    if (sessionId != null) {
                        context.put("sessionId", sessionId);
                    }
                    return new ParallelResult(task.agentName(), task.task(),
                            delegate(task.agentName(), task.task(), context));
                } finally {
                    ToolCallGuard.clearCurrentSession();
                    UserContext.clear();
                    ReviewTrace.releaseCtx();
                    MdcContext.clear();
                }
            });
        }

        long start = System.currentTimeMillis();
        List<Future<ParallelResult>> futures;
        try {
            futures = parallelExecutor.invokeAll(
                    callables, Math.max(1_000L, parallelTimeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return tasks.stream()
                    .map(t -> new ParallelResult(t.agentName(), t.task(),
                            SubAgentResult.failure("并行执行被中断", 0)))
                    .toList();
        }

        List<ParallelResult> results = new ArrayList<>(tasks.size());
        for (int i = 0; i < tasks.size(); i++) {
            ParallelTask task = tasks.get(i);
            Future<ParallelResult> future = futures.get(i);
            try {
                if (future.isCancelled()) {
                    results.add(new ParallelResult(task.agentName(), task.task(),
                            SubAgentResult.failure("并行执行超时（" + parallelTimeoutMs + "ms）",
                                    System.currentTimeMillis() - start)));
                } else {
                    results.add(future.get());
                }
            } catch (Exception e) {
                results.add(new ParallelResult(task.agentName(), task.task(),
                        SubAgentResult.failure("并行执行异常: " + e.getMessage(),
                                System.currentTimeMillis() - start)));
            }
        }
        log.info("并行子 Agent 执行完成: tasks={}, wallClock={}ms",
                tasks.size(), System.currentTimeMillis() - start);
        return results;
    }

    /**
     * 获取所有子 Agent 的能力描述（用于主 Agent 的 System Prompt 或 UI 展示）。
     */
    public String getAllCapabilities() {
        return agents.values().stream()
                .map(agent -> "【" + agent.getName() + "】\n" + agent.getCapability())
                .collect(Collectors.joining("\n\n"));
    }

    /** 获取所有子 Agent 名称列表（顺序即注册顺序） */
    public List<String> getAgentNames() {
        return new ArrayList<>(agents.keySet());
    }

    public boolean hasAgent(String name) {
        return agents.containsKey(name);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    @PreDestroy
    public void shutdown() {
        parallelExecutor.shutdownNow();
    }
}
