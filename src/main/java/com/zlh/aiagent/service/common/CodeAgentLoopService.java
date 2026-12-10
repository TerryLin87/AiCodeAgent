package com.zlh.aiagent.service.common;

import com.zlh.aiagent.config.DomainConfig;
import com.zlh.aiagent.data.common.*;
import com.zlh.aiagent.data.common.http.AgentResponse;
import com.zlh.aiagent.data.common.subagent.SubAgentResult;
import com.zlh.aiagent.enums.AgentStatus;
import com.zlh.aiagent.enums.CallType;
import com.zlh.aiagent.instances.*;
import com.zlh.aiagent.instances.subagent.ISubAgent;
import com.zlh.aiagent.model.DeepSeekModel;
import com.zlh.aiagent.model.DeepSeekStreamingChatModel;
import com.zlh.aiagent.tools.ToolCallGuard;
import com.zlh.aiagent.tools.ToolCallTrace;
import com.zlh.aiagent.utils.CancellationToken;
import com.zlh.aiagent.utils.MdcContext;
import com.zlh.aiagent.utils.ReviewTrace;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.tool.ToolProvider;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Agent 主循环服务：串起"限流 → 上下文压缩 → 指代消解 → 任务规划 → 长期记忆检索 →
 * 调用模型 → 工具轨迹同步 → 反思修正 → 记忆持久化"的完整闭环。
 *
 * <p>功能分区：
 * <ul>
 *   <li>【A】并发控制与上下文缓存</li>
 *   <li>【B】依赖注入</li>
 *   <li>【C】配置项</li>
 *   <li>【D】Assistant 定义与初始化</li>
 *   <li>【E】主执行入口（全局/会话双层限流 + CancellationToken）</li>
 *   <li>【F】复杂任务计划 → 工作记忆步骤</li>
 *   <li>【G】带引用的执行入口（返回正文 + citations）</li>
 *   <li>【G2】流式执行入口（SSE 用）</li>
 *   <li>【H】反思闭环</li>
 *   <li>【I】记忆与系统提示词构建</li>
 *   <li>【J】生命周期与资源回收</li>
 *   <li>【K】辅助与状态管理</li>
 *   <li>【L】请求取消</li>
 * </ul>
 */
@Slf4j
@Service
public class CodeAgentLoopService {

    //region 【A】并发控制与上下文缓存

    private final Semaphore globalSemaphore = new Semaphore(10);
    private final Map<String, Semaphore> sessionSemaphores = new ConcurrentHashMap<>();
    private final Map<String, String> pendingMemoryContext = new ConcurrentHashMap<>();
    private final Map<String, String> pendingPlanContext = new ConcurrentHashMap<>();
    /** sessionId -> 当前正在执行的 CancellationToken（供取消接口按 session 取消） */
    private final Map<String, CancellationToken> activeTokens = new ConcurrentHashMap<>();
    /** requestId -> sessionId（反向索引，/cancel by requestId 用） */
    private final Map<String, String> requestToSession = new ConcurrentHashMap<>();

    /**
     * 会话记忆窗口大小，统一对齐 {@link AgentSession#DEFAULT_MAX_MESSAGES}，
     * 避免代码里多处写死不同数值导致压缩阈值与 memory 上限错位。
     */
    private static final int MEMORY_WINDOW = AgentSession.DEFAULT_MAX_MESSAGES;
    private static final int MAX_CACHED_MEMORIES = 1000;

    //endregion

    //region 【B】依赖注入

    @Autowired
    @Qualifier("DeepSeekModel")
    private DeepSeekModel deepSeekModel;

    @Autowired
    private LongTermMemoryService longTermMemoryService;

    @Autowired
    private ContextCompressor contextCompressor;

    @Autowired
    private SessionManager sessionManager;

    @Autowired(required = false)
    private IPlanner planner;

    @Autowired
    private SubAgentRoutingService subAgentRoutingService;

    @Autowired
    private SelfEvaluationService evaluationService;

    @Autowired
    private AutoFixerService autoFixerService;

    @Autowired
    private ToolCallGuard toolCallGuard;

    @Autowired(required = false)
    private List<IToolPlugin> toolPlugins;

    @Autowired
    private DomainConfig domainConfig;

    @Autowired(required = false)
    @Qualifier("mcpToolProvider")
    private ToolProvider mcpToolProvider;

    @Autowired
    private UserStateTracker userStateTracker;

    @Autowired
    private CitationStore citationStore;

    @Autowired
    private WorkingMemoryService workingMemoryService;

    @Autowired
    private ToolCallTrace toolCallTrace;

    @Autowired
    private com.zlh.aiagent.service.common.response.ResponsePostProcessor postProcessor;

    @Autowired
    private AgentRunBudget agentRunBudget;

    @Autowired
    private com.zlh.aiagent.recorder.AgentRunRecorder agentRunRecorder;

    @Autowired(required = false)
    private List<IIntentHandler> intentHandlers;

    //endregion

    //region 【C】配置项

    @Value("${agent.reflexion.enabled:true}")
    private boolean reflexionEnabled;

    @Value("${agent.reflexion.score-threshold:7.0}")
    private double scoreThreshold;

    @Value("${agent.reflexion.max-duration-ms:30000}")
    private long reflexionMaxDurationMs;

    /** 强信号关键词自动路由（默认关闭，见 application.yml agent.subagent.auto-route）。 */
    @Value("${agent.subagent.auto-route:false}")
    private boolean subAgentAutoRoute;

    private volatile boolean shuttingDown = false;

    //endregion

    //region 【D】Assistant 定义与初始化

    private ICodingAssistant assistant;

    @PostConstruct
    public void init() {
        List<Object> activeTools = toolPlugins != null ? toolPlugins.stream()
                .filter(p -> p.getDomainName().equals(domainConfig.getName()))
                .flatMap(p -> p.getToolBeans().stream())
                .toList() : List.of();

        //允许本地工具为空，只要有 MCP 工具就行
        if (activeTools.isEmpty() && mcpToolProvider == null) {
            throw new IllegalStateException(
                    "领域 " + domainConfig.getName() + " 既没有注册本地工具，也没有 MCP 工具，无法启动");
        }

        var builder = AiServices.builder(ICodingAssistant.class)
                .chatModel(deepSeekModel)
                .streamingChatModel(new DeepSeekStreamingChatModel(deepSeekModel))
                .chatMemoryProvider(memoryId -> {
                    String sessionId = (String) memoryId;
                    return sessionManager.getOrCreateSession(sessionId).getChatMemory();
                })
                .systemMessageProvider(memoryId -> buildSystemPrompt((String) memoryId));

        builder.tools(activeTools.toArray(new Object[0]));

        if (mcpToolProvider != null) {
            builder.toolProvider(mcpToolProvider);
            log.info("已接入 MCP 工具提供者");
        } else {
            log.warn("MCP 工具提供者未注入，仅使用本地工具");
        }

        this.assistant = builder.build();

        log.info("CodingAssistant 初始化完成，领域={}, 本地工具数={}, 工具=[{}]",
                domainConfig.getName(),
                activeTools.size(),
                activeTools.stream()
                        .map(t -> t.getClass().getSimpleName())
                        .collect(Collectors.joining(", ")));
    }

    //endregion

    //region 【E】主执行入口（全局/会话双层限流 + 取消支持）

    public String execute(String userMessage) {
        return execute(UUID.randomUUID().toString(), userMessage);
    }

    public String execute(String sessionId, String userMessage) {
        return execute(sessionId, userMessage, null);
    }

    public String execute(String sessionId, String userMessage, CancellationToken cancelToken) {
        boolean globalAcquired = false;
        try {
            try {
                if (!globalSemaphore.tryAcquire(5, TimeUnit.SECONDS)) {
                    log.warn("全局限流触发，拒绝请求");
                    return "系统繁忙，请稍后重试";
                }
                globalAcquired = true;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return "请求已被取消";
            }

            CancellationToken effectiveToken = bindToken(sessionId, cancelToken);
            try {
                Semaphore sessionSem = sessionSemaphores.computeIfAbsent(sessionId, k -> new Semaphore(1));
                boolean sessionAcquired = false;
                try {
                    try {
                        if (!sessionSem.tryAcquire(3, TimeUnit.SECONDS)) {
                            log.warn("会话 {} 限流触发，拒绝请求", sessionId);
                            return "当前会话有请求正在处理，请稍后";
                        }
                        sessionAcquired = true;
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return "请求已被取消";
                    }
                    try {
                        checkCancelled(effectiveToken);
                        return doExecute(sessionId, userMessage, effectiveToken);
                    } catch (CancellationToken.CancelledException e) {
                        log.info("会话 {} 请求被取消: {}", sessionId, e.getMessage());
                        return "请求已被取消";
                    }
                } finally {
                    if (sessionAcquired) sessionSem.release();
                }
            } finally {
                globalSemaphore.release();
                unbindToken(sessionId, effectiveToken);
            }
        } finally {
            // no-op
        }
    }

    public String doExecute(String sessionId, String userMessage) {
        return doExecute(sessionId, userMessage, null);
    }

    public String doExecute(String sessionId, String userMessage, CancellationToken cancelToken) {
        // 全链路追溯：复用 TraceIdFilter 在请求线程写入的 traceId，
        // 后续模型 / 工具 / 检索 / MCP 的埋点都会挂到同一条 trace 上
        boolean traceBegun = ensureTrace("agent-chat");
        log.info("Agent 开始执行: session={}, message={}", sessionId, userMessage);
        long startTime = System.currentTimeMillis();
        String route = "mcp";
        String status = "OK";
        String errorMessage = null;

        resetToolsForSession(sessionId);
        agentRunBudget.start(sessionId);

        try {
            ExecutionPrepResult prep = prepareExecution(sessionId, userMessage, cancelToken, null);
            route = prep.route != null ? prep.route : "mcp";
            if (prep.subAgentResult != null) {
                return prep.subAgentResult;
            }
            AgentSession session = prep.session;
            String finalUserMessage = prep.finalUserMessage;

            checkCancelled(cancelToken);

            // 正式调用模型 (带工具执行)
            //    assistant.chat 走 AiServices 内部链，不会直接走我们的 doChat(token) 重载——
            //    因此同步路径的取消是"轮询式"的：规划前、压缩前、反思前等节点检查。
            //    如果需要细粒度中断同步工具循环，必须改走流式工具循环（C-3 下一阶段）。
            long modelStart = ReviewTrace.mark();
            String response = assistant.chat(sessionId, finalUserMessage);
            ReviewTrace.span("model_chat", modelStart, "session", sessionId,
                    "len", response == null ? 0 : response.length());

            checkCancelled(cancelToken);

            syncWorkingMemoryWithTrace(sessionId);

            // 反思与自动修正
            response = applyReflexion(sessionId, userMessage, response, cancelToken);

            // 预算耗尽：明确告知用户结论基于已有信息，避免“假成功”
            if (agentRunBudget.isExhausted(sessionId) && response != null) {
                response = response + "\n\n> 注：本轮已达到执行预算，以上结论基于已获取的信息；未完成部分请缩小范围后重试。";
            }

            checkCancelled(cancelToken);

            // 持久化长期记忆
            // 本轮对话消息（user + 最终 AiMessage，含工具调用过程）已由 AiServices 经 chatMemoryProvider
            // 自动写入同一个 ChatMemory（见 init() 第 177-180 行），此处不得再手动 add，
            // 否则每轮都会重复写一份（实测 3 轮多出 6 条重复消息）。
            longTermMemoryService.storeMemory(sessionId, "user", userMessage);
            longTermMemoryService.storeMemory(sessionId, "assistant", response);

            // 同步路径显式落库
            // Redis 模式下 getOrCreateSession 返回的是反序列化副本，assistant.chat 写入 chatMemory
            // 后不会自动写回 Redis；必须显式 replaceSessionMemory 触发 snapshot + put，
            // 否则下一轮从 Redis 读回时本轮消息会丢失。内存模式下此操作是同对象替换，无副作用。
            sessionManager.replaceSessionMemory(sessionId, session.getMessages());

            log.info("Agent 完成, 耗时: {}ms, 响应长度: {} 字符",
                    System.currentTimeMillis() - startTime, response.length());
            return response;

        } catch (CancellationToken.CancelledException ce) {
            status = "CANCELLED";
            errorMessage = ce.getMessage();
            log.info("会话 {} 执行被取消，不持久化本轮结果", sessionId);
            ReviewTrace.event("cancelled", "session", sessionId, "path", "sync");
            throw ce;
        } catch (Exception e) {
            status = "ERROR";
            errorMessage = e.getMessage();
            log.error("Agent 执行异常", e);
            ReviewTrace.error("doExecute", e, "session", sessionId);
            return "Agent 执行失败: " + e.getMessage() + "\n\n建议: " + getRecoverySuggestion(e);
        } finally {
            AgentRunBudget.Result budget = agentRunBudget.finish(sessionId);
            if (budget.exhausted()) {
                log.warn("会话 {} 本轮预算耗尽: {}", sessionId, budget.reason());
                if (!"ERROR".equals(status) && !"CANCELLED".equals(status)) {
                    status = "BUDGET";
                }
            }
            recordRun(sessionId, userMessage, route, status, budget, startTime, errorMessage);
            if (traceBegun) {
                ReviewTrace.end("session", sessionId, "path", "sync");
            }
            cleanupPendingContext(sessionId);
        }
    }

    private void recordRun(String sessionId, String userMessage, String route, String status,
                           AgentRunBudget.Result budget, long startTime, String errorMessage) {
        try {
            Long uid = com.zlh.aiagent.utils.UserContext.getUserId();
            agentRunRecorder.record(
                    sessionId,
                    uid == null ? null : String.valueOf(uid),
                    com.zlh.aiagent.utils.UserContext.getTenantId(),
                    domainConfig.getName(),
                    route,
                    userMessage,
                    toolCallTrace.get(sessionId).size(),
                    System.currentTimeMillis() - startTime,
                    status,
                    budget.exhausted(),
                    errorMessage);
        } catch (Exception e) {
            log.debug("记录 Agent 运行信息失败: {}", e.getMessage());
        }
    }

    /**
     * 确保当前线程有一条追溯上下文：已存在（如嵌套调用）则复用不新建，
     * 返回是否由本次调用开启，供 finally 中对称地结束，避免误关父链路。
     */
    private boolean ensureTrace(String scene) {
        if (ReviewTrace.active()) {
            return false;
        }
        ReviewTrace.begin(scene);
        return true;
    }

    //endregion

    //region 【F】复杂任务计划 → 工作记忆步骤

    private List<WorkingMemory.StepRecord> toStepRecords(AiMessage plan) {
        if (plan == null || plan.toolExecutionRequests() == null
                || plan.toolExecutionRequests().isEmpty()) {
            return List.of();
        }
        List<WorkingMemory.StepRecord> records = new ArrayList<>();
        int order = 1;
        for (var req : plan.toolExecutionRequests()) {
            records.add(WorkingMemory.StepRecord.builder()
                    .order(order++)
                    .action(req.name())
                    .params(req.arguments())
                    .description(req.name() + "(" + req.arguments() + ")")
                    .status(0)
                    .timestamp(java.time.LocalDateTime.now())
                    .build());
        }
        return records;
    }

    //endregion

    //region 【G】带引用的执行入口（返回正文 + citations）

    public AgentResponse executeWithCitations(String sessionId, String userMessage) {
        return executeWithCitations(sessionId, userMessage, null);
    }

    public AgentResponse executeWithCitations(String sessionId, String userMessage,
                                              CancellationToken cancelToken) {
        long start = System.currentTimeMillis();
        boolean globalAcquired = false;

        try {
            try {
                if (!globalSemaphore.tryAcquire(5, TimeUnit.SECONDS)) {
                    return AgentResponse.builder()
                            .sessionId(sessionId)
                            .content("系统繁忙，请稍后重试")
                            .citations(List.of())
                            .cancelled(false)
                            .executionTimeMs(System.currentTimeMillis() - start)
                            .build();
                }
                globalAcquired = true;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return AgentResponse.builder()
                        .sessionId(sessionId)
                        .content("请求已被取消")
                        .citations(List.of())
                        .cancelled(true)
                        .executionTimeMs(System.currentTimeMillis() - start)
                        .build();
            }

            CancellationToken effectiveToken = bindToken(sessionId, cancelToken);
            try {
                Semaphore sessionSem = sessionSemaphores.computeIfAbsent(sessionId, k -> new Semaphore(1));
                boolean sessionAcquired = false;
                try {
                    try {
                        if (!sessionSem.tryAcquire(3, TimeUnit.SECONDS)) {
                            return AgentResponse.builder()
                                    .sessionId(sessionId)
                                    .content("当前会话有请求正在处理，请稍后")
                                    .citations(List.of())
                                    .cancelled(false)
                                    .executionTimeMs(System.currentTimeMillis() - start)
                                    .build();
                        }
                        sessionAcquired = true;
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return AgentResponse.builder()
                                .sessionId(sessionId)
                                .content("请求已被取消")
                                .citations(List.of())
                                .cancelled(true)
                                .executionTimeMs(System.currentTimeMillis() - start)
                                .build();
                    }

                    try {
                        checkCancelled(effectiveToken);
                        citationStore.clearSession(sessionId);

                        String rawContent = doExecute(sessionId, userMessage, effectiveToken);

                        com.zlh.aiagent.service.common.response.ResponsePostProcessor.Processed processed =
                                postProcessor.process(sessionId, rawContent);
                        List<Citation> citations = processed.citations();
                        String cleanContent = processed.content();

                        List<String> toolCalls = toolCallTrace.getToolNames(sessionId);
                        Map<String, Object> metadata = new HashMap<>();
                        WorkingMemory wm = workingMemoryService.get(sessionId);
                        if (wm != null) {
                            metadata.put("goal", wm.getGoal());
                            metadata.put("completedSteps", wm.getCompletedSteps());
                            metadata.put("totalSteps", wm.getTotalSteps());
                            metadata.put("currentPhase", wm.getCurrentPhase());
                        }

                        // 后处理是否发生过清洗，供前端提示
                        if (processed.corrected()) {
                            metadata.put("corrected", true);
                        }

                        return AgentResponse.builder()
                                .sessionId(sessionId)
                                .content(cleanContent)
                                .citations(citations)
                                .toolCalls(toolCalls)
                                .metadata(metadata)
                                .cancelled(false)
                                .executionTimeMs(System.currentTimeMillis() - start)
                                .build();
                    } catch (CancellationToken.CancelledException ce) {
                        return AgentResponse.builder()
                                .sessionId(sessionId)
                                .content("请求已被取消")
                                .citations(List.of())
                                .cancelled(true)
                                .executionTimeMs(System.currentTimeMillis() - start)
                                .build();
                    }
                } finally {
                    if (sessionAcquired) sessionSem.release();
                }
            } finally {
                if (globalAcquired) globalSemaphore.release();
                unbindToken(sessionId, effectiveToken);
            }
        } finally {
            // no-op
        }
    }

    public List<Citation> extractCitations(String sessionId, String content) {
        return postProcessor.process(sessionId, content).citations();
    }

    //endregion

    //region 【G2】流式执行入口（SSE 用，支持取消）

    public void streamExecute(String sessionId, String userMessage, IAgentStreamCallback callback) {
        streamExecute(sessionId, userMessage, null, callback);
    }

    public void streamExecute(String sessionId, String userMessage,
                              String requestId, IAgentStreamCallback callback) {
        Objects.requireNonNull(callback, "callback cannot be null");

        // 为流式请求创建全局可查的 CancellationToken，按 requestId 注册
        CancellationToken token = requestId != null
                ? CancellationToken.create(requestId)
                : CancellationToken.create("req-" + sessionId + "-" + System.currentTimeMillis());

        long startAcquire = System.currentTimeMillis();
        CancellationToken effectiveToken = null;
        boolean globalAcquired = false;

        try {
            try {
                if (!globalSemaphore.tryAcquire(5, TimeUnit.SECONDS)) {
                    log.warn("全局限流触发，拒绝流式请求");
                    callback.onError(new RuntimeException("系统繁忙，请稍后重试"));
                    return;
                }
                globalAcquired = true;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.info("流式请求在等待全局限流时被中断, sessionId={}", sessionId);
                token.cancel();
                callback.onError(new CancellationToken.CancelledException("请求已被取消"));
                return;
            }

            effectiveToken = bindToken(sessionId, token);
            if (requestId != null) requestToSession.put(requestId, sessionId);

            Semaphore sessionSem = sessionSemaphores.computeIfAbsent(sessionId, k -> new Semaphore(1));
            boolean sessionAcquired = false;
            try {
                try {
                    if (!sessionSem.tryAcquire(3, TimeUnit.SECONDS)) {
                        log.warn("会话 {} 限流触发，拒绝流式请求", sessionId);
                        callback.onError(new RuntimeException("当前会话有请求正在处理，请稍后"));
                        return;
                    }
                    sessionAcquired = true;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    log.info("流式请求在等待会话限流时被中断, sessionId={}", sessionId);
                    token.cancel();
                    callback.onError(new CancellationToken.CancelledException("请求已被取消"));
                    return;
                }
                checkCancelled(effectiveToken);
                doStreamExecute(sessionId, userMessage, callback, effectiveToken);
            } finally {
                if (sessionAcquired) sessionSem.release();
            }
        } finally {
            if (globalAcquired) globalSemaphore.release();
            if (requestId != null) requestToSession.remove(requestId);
            if (effectiveToken != null) unbindToken(sessionId, effectiveToken);
            token.dispose();
            log.info("流式请求结束, sessionId={}, cost={}ms",
                    sessionId, System.currentTimeMillis() - startAcquire);
        }
    }

    private void doStreamExecute(String sessionId, String userMessage,
                                 IAgentStreamCallback callback,
                                 CancellationToken cancelToken) {
        // 全链路追溯：SSE 子线程里重新挂上 traceId（由 ChatController 透传进来），
        // 使流式路径的模型 / 工具 / 检索埋点与请求入口同属一条 trace
        boolean traceBegun = ensureTrace("agent-stream");
        // 长链路中被第三方组件清空 MDC 时自愈（有 CTX 就能补回 traceId）
        MdcContext.ensure();
        log.info("Agent 开始流式执行: session={}, message={}", sessionId, userMessage);
        long startTime = System.currentTimeMillis();
        String route = "mcp";
        String status = "OK";
        String errorMessage = null;

        resetToolsForSession(sessionId);
        citationStore.clearSession(sessionId);
        agentRunBudget.start(sessionId);
        StringBuilder fullText = new StringBuilder();

        try {
            ExecutionPrepResult prep = prepareExecution(sessionId, userMessage, cancelToken, callback);
            route = prep.route != null ? prep.route : "mcp";
            // 准备阶段（意图处理器/记忆/检索）可能触发内部组件清理 MDC，进入执行前再对齐一次
            MdcContext.ensure();

            // 命中子Agent：真流式执行（子 Agent 内部逐 token 下发）
            if (prep.streamSubAgent != null) {
                AgentSession session = prep.session;
                try {
                    // 透传 sessionId：法务咨询等子 Agent 需要读取本会话历史实现多轮追问
                    Map<String, Object> subContext = new HashMap<>();
                    subContext.put("sessionId", sessionId);
                    String subContent = prep.streamSubAgent.executeStream(
                            prep.streamTask, subContext, callback);
                    if (cancelToken != null && cancelToken.isCancelled()) {
                        throw new CancellationToken.CancelledException("请求已取消");
                    }
                    String finalContent = subContent == null ? "" : subContent;
                    // 子 Agent 直接向 callback 下发 token，外层 fullText 不会累积；
                    // 这里补记一次，保证 trace_end 的 responseLen 与真实响应一致
                    fullText.append(finalContent);
                    // 写记忆（短期 + 长期），与同步路径保持一致；长期记忆存清洗后的文本
                    String storedContent = postProcessor.process(sessionId, finalContent).content();
                    session.getChatMemory().add(UserMessage.from(userMessage));
                    session.getChatMemory().add(AiMessage.from(storedContent));
                    longTermMemoryService.storeMemory(sessionId, "user", userMessage);
                    longTermMemoryService.storeMemory(sessionId, "assistant", storedContent);
                    sessionManager.replaceSessionMemory(sessionId, session.getMessages());
                    callback.onDone(finalContent);
                } catch (CancellationToken.CancelledException ce) {
                    throw ce;
                } catch (Exception e) {
                    log.error("子Agent流式执行失败", e);
                    callback.onError(e);
                }
                return;
            }

            // 命中子Agent但无流式实现：分块回放同步结果
            // （逐字符 + 10ms 休眠会让 1000 字答案卡 10 秒，这里按块下发）
            if (prep.subAgentResult != null) {
                String subContent = prep.subAgentResult;
                int chunkSize = 24;
                for (int i = 0; i < subContent.length(); i += chunkSize) {
                    checkCancelled(cancelToken);
                    callback.onToken(subContent.substring(i, Math.min(subContent.length(), i + chunkSize)));
                }
                callback.onDone(subContent);
                return;
            }
            AgentSession session = prep.session;
            String finalUserMessage = prep.finalUserMessage;

            checkCancelled(cancelToken);

            // ★ 核心：直接调用流式接口
            MdcContext.ensure();
            long modelStart = ReviewTrace.mark();
            final long[] firstTokenAt = {0};
            dev.langchain4j.service.TokenStream tokenStream = assistant.chatStream(sessionId, finalUserMessage);

            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<Throwable> errorRef = new AtomicReference<>();
            final StringBuilder buffer = new StringBuilder(); // 用于拦截未闭合的标签

            tokenStream
                    .onPartialResponse(token -> {
                        if (cancelToken != null && cancelToken.isCancelled()) return;
                        if (firstTokenAt[0] == 0) firstTokenAt[0] = System.currentTimeMillis();
                        fullText.append(token);
                        buffer.append(token);

                        // 检查 buffer 里是否有未闭合的 '['
                        int lastOpenBracket = buffer.lastIndexOf("[");
                        int lastCloseBracket = buffer.lastIndexOf("]");

                        if (lastOpenBracket > lastCloseBracket) {
                            // 说明有没闭合的 '['，比如 '[ref'，暂缓推给前端
                            String toSend = buffer.substring(0, lastOpenBracket);
                            if (!toSend.isEmpty()) {
                                callback.onToken(toSend);
                                // 保留 '[' 之后的内容在 buffer 里等下一次拼接
                                buffer.delete(0, lastOpenBracket);
                            }
                        } else {
                            // 标签闭合或没有标签：剥离 [ref:...] 标记后再推给前端
                            String toSend = buffer.toString().replaceAll("\\[ref:[^\\]]*\\]", "");
                            if (!toSend.isEmpty()) {
                                callback.onToken(toSend);
                            }
                            buffer.setLength(0); // 清空 buffer
                        }
                    })
                    .onToolExecuted(toolExecution -> {
                        String result = toolExecution.result();
                        boolean hitlBlocked = result != null && (result.startsWith("[HITL_DENIED")
                                || result.startsWith("[HITL_TIMEOUT")
                                || result.startsWith("[HITL_UNAVAILABLE"));
                        if (hitlBlocked) {
                            // 工具被人工确认拦截，不向用户展示为“已执行”
                            callback.onEvent("event", "工具未执行（人工确认未通过）: "
                                    + toolExecution.request().name());
                            return;
                        }
                        callback.onEvent("event", "已执行工具: " + toolExecution.request().name());
                        // 结构化工具轨迹：前端据此渲染“已调用工具”列表（含 MCP 工具）
                        callback.onToolCalls(java.util.List.of(toolExecution.request()));
                    })
                    .onCompleteResponse(response -> {
                        latch.countDown();
                    })
                    .onError(error -> {
                        errorRef.set(error);
                        latch.countDown();
                    })
                    .start();

            // 阻塞等待流式输出完成
            latch.await();

            if (errorRef.get() != null) {
                if (errorRef.get() instanceof CancellationToken.CancelledException) {
                    throw (CancellationToken.CancelledException) errorRef.get();
                }
                throw new RuntimeException(errorRef.get());
            }

            if (cancelToken != null && cancelToken.isCancelled()) {
                return;
            }

            // 流式模型环节埋点：耗时 / 首 token 延迟 / 输出长度，与同步路径 model_chat 同口径
            ReviewTrace.span("model_chat", modelStart, "session", sessionId,
                    "len", fullText.length(),
                    "firstTokenMs", firstTokenAt[0] > 0 ? firstTokenAt[0] - modelStart : -1,
                    "path", "stream");

            String finalText = fullText.toString();
            if (agentRunBudget.isExhausted(sessionId)) {
                finalText = finalText + "\n\n> 注：本轮已达到执行预算，以上结论基于已获取的信息；未完成部分请缩小范围后重试。";
                callback.onEvent("budget_exhausted", "本轮已达到执行预算，已基于现有信息收尾");
            }

            // 持久化长期记忆（存清洗后的文本，避免幻觉法名进入记忆库）
            String storedContent = postProcessor.process(sessionId, finalText).content();
            longTermMemoryService.storeMemory(sessionId, "user", userMessage);
            longTermMemoryService.storeMemory(sessionId, "assistant", storedContent);
            sessionManager.replaceSessionMemory(sessionId, session.getMessages());

            // 在 trace 上下文内回调完成：引用提取等下游日志/埋点仍能归属到同一条 trace
            callback.onDone(finalText);

        } catch (CancellationToken.CancelledException ce) {
            status = "CANCELLED";
            errorMessage = ce.getMessage();
            log.info("流式会话 {} 执行被取消", sessionId);
            ReviewTrace.event("cancelled", "session", sessionId, "path", "stream");
            callback.onError(ce);
            return;
        } catch (Exception e) {
            status = "ERROR";
            errorMessage = e.getMessage();
            log.error("流式执行异常", e);
            ReviewTrace.error("doStreamExecute", e, "session", sessionId);
            callback.onError(e);
            return;
        } finally {
            AgentRunBudget.Result budget = agentRunBudget.finish(sessionId);
            if (budget.exhausted()) {
                log.warn("会话 {} 流式本轮预算耗尽: {}", sessionId, budget.reason());
                if (!"ERROR".equals(status) && !"CANCELLED".equals(status)) {
                    status = "BUDGET";
                }
            }
            recordRun(sessionId, userMessage, route, status, budget, startTime, errorMessage);
            if (traceBegun) {
                ReviewTrace.end("session", sessionId, "path", "stream",
                        "responseLen", fullText.length());
            }
            cleanupPendingContext(sessionId);
        }
    }

    private ChatRequest buildChatRequest(AgentSession session, String userMessage) {
        List<ChatMessage> msgs = new ArrayList<>(session.getChatMemory().messages());
        msgs.add(new UserMessage(userMessage));
        return ChatRequest.builder().messages(msgs).build();
    }

    //endregion

    //region 【H】反思闭环

    private String applyReflexion(String sessionId, String userMessage, String response) {
        return applyReflexion(sessionId, userMessage, response, null);
    }

    private String applyReflexion(String sessionId, String userMessage, String response,
                                  CancellationToken cancelToken) {
        if (!reflexionEnabled) {
            log.debug("会话 {} 反思已关闭，跳过", sessionId);
            return response;
        }
        if (response == null || response.isBlank()) return response;
        if (!shouldReflect(userMessage)) {
            log.debug("会话 {} 任务类型不需要反思，跳过", sessionId);
            return response;
        }

        long reflectStart = System.currentTimeMillis();
        try {
            checkCancelled(cancelToken);
            EvaluationResult eval = evaluationService.evaluate(response, userMessage);
            log.info("会话 {} 反思评估: 总分={}, 通过={}",
                    sessionId, eval.getOverallScore(), eval.isPassed());

            if (System.currentTimeMillis() - reflectStart > reflexionMaxDurationMs) {
                log.warn("会话 {} 评估耗时超过上限 {}ms，跳过修正",
                        sessionId, reflexionMaxDurationMs);
                return response;
            }
            checkCancelled(cancelToken);

            if (eval.isPassed() || eval.getOverallScore() >= scoreThreshold) {
                return response;
            }

            log.info("会话 {} 质量未达标（{} < {}），触发自动修正",
                    sessionId, eval.getOverallScore(), scoreThreshold);

            var fixResult = autoFixerService.fix(response, userMessage, eval);

            if (System.currentTimeMillis() - reflectStart > reflexionMaxDurationMs) {
                log.warn("会话 {} 修正耗时超过上限 {}ms，保留原答案",
                        sessionId, reflexionMaxDurationMs);
                return response;
            }
            checkCancelled(cancelToken);

            if (fixResult.isPassed()
                    && fixResult.getFinalContent() != null
                    && !fixResult.getFinalContent().isBlank()) {
                log.info("会话 {} 修正成功: {} → {}，尝试 {} 轮",
                        sessionId,
                        eval.getOverallScore(),
                        fixResult.getFinalEvaluation().getOverallScore(),
                        fixResult.getAttempts());
                return fixResult.getFinalContent();
            }

            log.warn("会话 {} 修正未达标或内容为空，保留原答案", sessionId);
            return response;

        } catch (CancellationToken.CancelledException ce) {
            log.info("会话 {} 反思阶段被取消", sessionId);
            throw ce;
        } catch (Exception e) {
            log.warn("会话 {} 反思环节异常，保留原答案: {}", sessionId, e.getMessage());
            return response;
        }
    }

    private boolean shouldReflect(String userMessage) {
        if (userMessage == null || userMessage.isBlank()) return false;
        List<String> keywords = domainConfig != null && domainConfig.getReflectKeywords() != null
                ? domainConfig.getReflectKeywords()
                : Arrays.asList("实现", "生成", "重构", "方案", "分析", "设计",
                "优化", "评审", "review", "检查");
        String lower = userMessage.toLowerCase();
        return keywords.stream().anyMatch(lower::contains);
    }

    //endregion

    //region 【I】记忆与系统提示词构建

    private ChatMemory memoryOf(String sessionId) {
        AgentSession session = sessionManager.getOrCreateSession(sessionId);
        return session.getChatMemory();
    }

    private String buildSystemPrompt(String sessionId) {
        String basePrompt = domainConfig.getSystemPrompt();
        if (basePrompt == null || basePrompt.isBlank()) {
            basePrompt = "你是一个智能助手。";
        }

        StringBuilder sb = new StringBuilder(basePrompt);

        String planContext = pendingPlanContext.get(sessionId);
        if (planContext != null && !planContext.isEmpty()) {
            sb.append("\n\n【本轮任务执行计划（请按此计划逐步执行，可调用工具/子 Agent 完成每一步）】\n")
                    .append(planContext);
        }

        String memoryContext = pendingMemoryContext.get(sessionId);
        if (memoryContext != null && !memoryContext.isEmpty()) {
            sb.append("\n\n【相关历史记录（供参考，非本轮用户输入）】\n")
                    .append(memoryContext);
        }

        String workingMemoryPrompt = workingMemoryService.renderForPrompt(sessionId);
        if (!workingMemoryPrompt.isEmpty()) {
            sb.append(workingMemoryPrompt);
        }

        return sb.toString();
    }

    //endregion

    //region 【J】生命周期与资源回收

    @PreDestroy
    public void shutdown() {
        this.shuttingDown = true;
        // 关停时把所有活跃请求都标记为取消，释放 OkHttp 连接
        activeTokens.values().forEach(CancellationToken::cancel);
        log.info("CodeAgentLoopService marked as shutting down, {} active requests cancelled",
                activeTokens.size());
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 300_000)
    public void evictStaleResources() {
        Set<String> alive = new HashSet<>(sessionManager.getAllSessionIds());
        pendingMemoryContext.keySet().removeIf(id -> !alive.contains(id));
        pendingPlanContext.keySet().removeIf(id -> !alive.contains(id));
        workingMemoryService.getAllSessionIds().stream()
                .filter(id -> !alive.contains(id))
                .forEach(workingMemoryService::clear);

        toolCallGuard.evict(alive);
        toolCallTrace.evict(alive);

        sessionSemaphores.entrySet().removeIf(entry -> {
            if (alive.contains(entry.getKey())) return false;
            Semaphore sem = entry.getValue();
            if (sem.tryAcquire()) {
                sem.release();
                return true;
            }
            return false;
        });

        // 清理已结束的取消令牌
        activeTokens.entrySet().removeIf(e -> {
            CancellationToken t = e.getValue();
            return t == null || t.isCancelled();
        });
        requestToSession.entrySet().removeIf(e -> !activeTokens.containsKey(e.getValue()));
    }

    //endregion

    //region 【K】辅助与状态管理

    private String formatMemoryContext(List<MemoryDocument> memories) {
        if (memories == null || memories.isEmpty()) return "";
        return memories.stream()
                .map(m -> String.format("[%s] %s: %s",
                        m.getTimestamp() != null ? m.getTimestamp().toLocalTime().toString() : "未知",
                        "user".equals(m.getRole()) ? "用户" : "助手",
                        m.getContent() != null && m.getContent().length() > 300
                                ? m.getContent().substring(0, 300) + "..."
                                : m.getContent()))
                .collect(Collectors.joining("\n\n"));
    }

    private String getRecoverySuggestion(Exception e) {
        String message = e.getMessage();
        if (message == null) return "请检查系统状态后重试";
        if (message.contains("timeout") || message.contains("超时")) {
            return "请求超时，建议简化任务或稍后重试";
        }
        if (message.contains("permission") || message.contains("权限")) {
            return "权限不足，请检查文件或服务权限";
        }
        if (message.contains("not found") || message.contains("未找到")) {
            return "未找到相关信息，请检查关键词是否准确";
        }
        return "请检查日志后重试";
    }

    private boolean isComplex(String userMessage) {
        try {
            return subAgentRoutingService.isComplexTask(userMessage);
        } catch (Exception e) {
            log.warn("复杂度判断失败，按简单任务处理: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 重置会话工具状态（同步/流式共用）
     */
    private void resetToolsForSession(String sessionId) {
        toolCallGuard.reset(sessionId);
        ToolCallGuard.setCurrentSession(sessionId);
        toolCallTrace.clear(sessionId);
    }

    /**
     * 清理会话pending上下文（同步/流式共用）
     */
    private void cleanupPendingContext(String sessionId) {
        pendingMemoryContext.remove(sessionId);
        pendingPlanContext.remove(sessionId);
        ToolCallGuard.clearCurrentSession();
    }

    /**
     * 前置准备返回结果（内部类即可，泛型全）
     */
    private static class ExecutionPrepResult {
        AgentSession session;
        String finalUserMessage;
        String subAgentResult; // 非空表示命中子Agent直接返回（同步结果，逐字回放）
        ISubAgent streamSubAgent; // 非空表示命中子Agent且走真流式执行
        String streamTask;        // 真流式执行的子任务文本
        String route = "mcp";     // mcp / subagent:xxx / intent:xxx，用于运行记录
    }

    /**
     * 执行前置准备（同步/流式共用）。
     *
     * <p>通用层：不感知具体业务。所有业务意图由 {@link IIntentHandler} 处理，
     * 这里只负责“遍历 Handler，谁先命中谁处理；都没命中走 MCP 主链路”。</p>
     */
    private ExecutionPrepResult prepareExecution(String sessionId, String userMessage,
                                                 CancellationToken cancelToken,
                                                 IAgentStreamCallback streamCallback) throws Exception {
        ExecutionPrepResult result = new ExecutionPrepResult();
        checkCancelled(cancelToken);

        // 1. 获取会话
        AgentSession session = sessionManager.getOrCreateSession(sessionId);
        result.session = session;

        // 2. 上下文压缩
        ChatMemory memory = memoryOf(sessionId);
        if (contextCompressor.needsCompression(sessionId, memory.messages())) {
            checkCancelled(cancelToken);
            if (streamCallback != null) streamCallback.onEvent("event", "开始上下文压缩");
            List<ChatMessage> compressed = contextCompressor.compress(sessionId, memory.messages());
            sessionManager.replaceSessionMemory(sessionId, compressed);
        }

        checkCancelled(cancelToken);

        // 3. 指代消解
        userStateTracker.recordState(sessionId, userMessage);
        String resolvedRef = userStateTracker.resolveReference(sessionId, userMessage);
        String finalUserMessage = userMessage;
        if (resolvedRef != null) {
            finalUserMessage = userMessage + "\n\n[系统提示：用户提到的指代实际是指：'" + resolvedRef + "']";
            if (streamCallback != null) streamCallback.onEvent("event", "已做指代消解");
        }
        result.finalUserMessage = finalUserMessage;

        checkCancelled(cancelToken);

        // 4. 复杂任务计划
        if (planner != null && isComplex(userMessage)) {
            checkCancelled(cancelToken);
            if (streamCallback != null) streamCallback.onEvent("plan", "开始生成执行计划");
            long planStart = System.currentTimeMillis();
            try {
                AiMessage plan = planner.plan(userMessage, cancelToken);
                String planText = plan != null ? plan.text() : null;
                if (planText != null && !planText.isBlank()) {
                    pendingPlanContext.put(sessionId, planText);
                    List<WorkingMemory.StepRecord> steps = toStepRecords(plan);
                    if (!steps.isEmpty()) {
                        workingMemoryService.initSteps(sessionId, userMessage, steps);
                        if (streamCallback != null) streamCallback.onEvent("plan", "生成计划完成，步骤数:" + steps.size());
                    }
                }
            } catch (CancellationToken.CancelledException ce) {
                throw ce;
            } catch (Exception e) {
                log.warn("生成执行计划失败，按普通任务处理: {}", e.getMessage());
            }
        }

        checkCancelled(cancelToken);

        // 5. 长期记忆检索（默认按会话隔离，避免跨用户召回）
        List<MemoryDocument> relevantMemories = longTermMemoryService.retrieveRelevantMemories(sessionId, userMessage, 3);
        pendingMemoryContext.put(sessionId, formatMemoryContext(relevantMemories));

        checkCancelled(cancelToken);

        // 6. 意图 Handler 遍历（通用层，不感知具体业务）
        if (intentHandlers != null && !intentHandlers.isEmpty()) {
            Map<String, Object> handlerContext = new HashMap<>();
            handlerContext.put("cancelToken", cancelToken);
            // 透传 sessionId：子 Agent 可通过会话历史实现多轮问答
            handlerContext.put("sessionId", sessionId);

            for (IIntentHandler handler : intentHandlers) {
                if (handler.matches(finalUserMessage)) {
                    log.info("意图命中: handler={}", handler.getName());
                    ReviewTrace.event("intent_hit", "session", sessionId,
                            "handler", handler.getName());

                    // 流式场景：若该意图声明了承接的子 Agent，则交给外层真流式执行（逐 token 下发）
                    if (streamCallback != null) {
                        ISubAgent streamAgent = handler.getStreamSubAgent(finalUserMessage);
                        if (streamAgent != null) {
                            result.streamSubAgent = streamAgent;
                            result.streamTask = finalUserMessage;
                            result.route = "subagent:" + streamAgent.getName();
                            return result;
                        }
                    }

                    CommonIntentResult handlerResult = handler.handle(sessionId, finalUserMessage, handlerContext);
                    if (handlerResult.isHandled()) {
                        String content = handlerResult.getContent();
                        // 写记忆（短期 + 长期）
                        session.getChatMemory().add(UserMessage.from(userMessage));
                        session.getChatMemory().add(AiMessage.from(content));
                        longTermMemoryService.storeMemory(sessionId, "user", userMessage);
                        longTermMemoryService.storeMemory(sessionId, "assistant", content);
                        sessionManager.replaceSessionMemory(sessionId, session.getMessages());
                        result.subAgentResult = content;
                        result.route = "intent:" + handler.getName();
                        return result;
                    }
                    log.info("意图命中但未处理，交给下一个 Handler: handler={}", handler.getName());
                }
            }
            log.info("无意图 Handler 命中，走 MCP 主链路");
        }

        // 7. 可选：强信号关键词自动路由（默认关闭）。
        //    与 Handler 不同，这里不感知具体业务；命中强信号才委托子 Agent，
        //    未命中保持 result 为空，继续走 MCP 主链路。
        if (subAgentAutoRoute) {
            checkCancelled(cancelToken);
            SubAgentRoutingService.RouteDecision decision =
                    subAgentRoutingService.routeByStrongKeyword(finalUserMessage);
            if (decision != null) {
                ReviewTrace.event("subagent_route", "session", sessionId, "agent", decision.agentName());
                String routedTask = decision.rewrittenTask() != null ? decision.rewrittenTask() : finalUserMessage;
                if (streamCallback != null) {
                    ISubAgent streamAgent = subAgentRoutingService.agentOf(decision.agentName());
                    if (streamAgent != null) {
                        log.info("子 Agent 自动路由命中（流式）: {}（{}）", decision.agentName(), decision.reason());
                        result.streamSubAgent = streamAgent;
                        result.streamTask = routedTask;
                        result.route = "subagent:" + decision.agentName();
                        return result;
                    }
                }
                Map<String, Object> routeContext = new HashMap<>();
                routeContext.put("sessionId", sessionId);
                SubAgentResult routed = subAgentRoutingService.executeDecision(decision, routeContext);
                if (routed != null && routed.isSuccess() && routed.getContent() != null) {
                    log.info("子 Agent 自动路由命中: {}（{}）", decision.agentName(), decision.reason());
                    String content = routed.getContent();
                    session.getChatMemory().add(UserMessage.from(userMessage));
                    session.getChatMemory().add(AiMessage.from(content));
                    longTermMemoryService.storeMemory(sessionId, "user", userMessage);
                    longTermMemoryService.storeMemory(sessionId, "assistant", content);
                    sessionManager.replaceSessionMemory(sessionId, session.getMessages());
                    result.subAgentResult = content;
                    result.route = "subagent:" + decision.agentName();
                    return result;
                }
                log.info("子 Agent 自动路由执行失败，回落到 MCP 主链路: {}", decision.agentName());
            }
        }

        return result;
    }

    public AgentStatus getStatus() { return AgentStatus.IDLE; }

    public void reset() {
        sessionManager.clearAllSessions();
        pendingMemoryContext.clear();
        pendingPlanContext.clear();
        sessionSemaphores.clear();
        toolCallGuard.clearAll();
        toolCallTrace.clearAll();
        workingMemoryService.getAllSessionIds()
                .forEach(workingMemoryService::clear);
        // 重置时也清掉所有活动令牌
        activeTokens.values().forEach(CancellationToken::cancel);
        activeTokens.clear();
        requestToSession.clear();
        log.info("Agent 已重置");
    }

    public int getActiveSessionCount() { return sessionManager.getActiveSessionCount(); }

    private void syncWorkingMemoryWithTrace(String sessionId) {
        List<ToolCallTrace.Record> records = toolCallTrace.get(sessionId);
        if (records.isEmpty()) return;
        for (ToolCallTrace.Record r : records) {
            if (r.isSuccess()) {
                workingMemoryService.markStepCompletedByAction(
                        sessionId, r.getToolName(), r.getResultSummary());
            } else {
                workingMemoryService.markStepFailedByAction(
                        sessionId, r.getToolName(), r.getResultSummary());
            }
        }
    }

    //endregion

    //region 【L】请求取消

    private static void checkCancelled(CancellationToken t) {
        if (t != null) t.throwIfCancelled();
    }

    /** 把令牌绑定到 session：调用方传了就放入 active 表，没传就不绑定（无法按 sessionId 取消，但不影响正常执行）。 */
    private CancellationToken bindToken(String sessionId, CancellationToken incoming) {
        if (incoming == null) {
            return null;
        }
        CancellationToken prev = activeTokens.put(sessionId, incoming);
        // 如果上一个令牌还在跑，说明前一个请求应该已结束（双层信号量会挡住并发）；
        // 保险起见，把它标记为取消，防止极端情况下的悬挂。
        if (prev != null && prev != incoming) {
            prev.cancel();
        }
        return incoming;
    }

    private void unbindToken(String sessionId, CancellationToken t) {
        if (t != null) {
            activeTokens.remove(sessionId, t);
        }
    }

    /**
     * 按 sessionId 取消当前正在执行的请求（同步/流式都行）。
     * @return true 表示找到并触发了取消；false 表示该 session 当前没有活动请求。
     */
    public boolean cancelBySession(String sessionId) {
        CancellationToken t = activeTokens.get(sessionId);
        if (t == null) return false;
        log.info("按 sessionId {} 取消请求", sessionId);
        t.cancel();
        return true;
    }

    /**
     * 按 requestId 取消（流式请求专用，requestId 由前端在 SSE 连接建立时生成）。
     */
    public boolean cancelByRequestId(String requestId) {
        return CancellationToken.cancel(requestId);
    }

    /**
     * 反向查询：给定 requestId 返回其所属 sessionId，无则 null。
     */
    public String sessionOfRequest(String requestId) {
        return requestToSession.get(requestId);
    }

    //endregion
}
