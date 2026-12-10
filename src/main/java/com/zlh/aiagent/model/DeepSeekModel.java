package com.zlh.aiagent.model;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.zlh.aiagent.data.common.execeptions.ModelCircuitOpenException;
import com.zlh.aiagent.data.common.execeptions.ModelUnavailableException;
import com.zlh.aiagent.enums.CallType;
import com.zlh.aiagent.instances.IStreamChatCallback;
import com.zlh.aiagent.recorder.TokenUsageRecorder;
import com.zlh.aiagent.tools.ToolCallGuard;
import com.zlh.aiagent.utils.CancellationToken;
import com.zlh.aiagent.utils.LogSanitizer;
import com.zlh.aiagent.utils.MdcContext;
import com.zlh.aiagent.utils.ReviewTrace;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.*;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import okhttp3.sse.EventSource;
import okhttp3.sse.EventSourceListener;
import okhttp3.sse.EventSources;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * DeepSeek Chat Model 实现
 * - 支持 thinking 模式、reasoning_content 解析
 * - 支持 tool calling（function calling）
 * - 按 CallType 路由到 main / reasoning / cheap 三档模型
 * - 熔断器按模型名隔离，推理档熔断时自动降级到主力档
 * - 支持 SSE 流式输出（streamChat，阻塞到本轮流结束）
 * - 支持协作式请求取消（CancellationToken）
 */
@Slf4j
public class DeepSeekModel implements ChatModel {

    //region 【A】配置、模型选择与熔断

    private static final String DEFAULT_API_URL = "https://api.deepseek.com/chat/completions";
    private static final int MAX_RETRIES = 2;

    private final String apiUrl;
    private final String apiKey;
    /** 兼容字段：即 mainModelName */
    private final String modelName;
    private final String mainModelName;
    private final String reasoningModelName;
    private final String cheapModelName;
    private final boolean enableThinking;
    private final String reasoningEffort;
    private final OkHttpClient httpClient;
    private final TokenUsageRecorder tokenUsageRecorder;

    /** 熔断器配置（所有模型共享滑动窗口参数） */
    private final CircuitBreakerRegistry breakerRegistry;
    /** modelName -> 独立熔断器 */
    private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();

    /** 由 RedisConfig 提供的 ObjectMapper（注册了 JavaTimeModule），供 JSON 扩展用 */
    @Autowired
    @Qualifier("agentSessionObjectMapper")
    private ObjectMapper objectMapper;

    /**
     * LLM 报文落盘策略（同步与流式共用）：
     * full=完整请求/响应 JSON；summary=只记条数/长度等摘要；off=不记。
     * 生产环境可切 summary 控制日志量，排障时临时切 full。
     */
    @Value("${agent.trace.llm-payload:full}")
    private String llmPayloadMode;

    /** 日志 PII 脱敏开关（身份证/手机号/银行卡/邮箱）；排障确需原文时临时设 false。 */
    @Value("${agent.trace.mask-pii:true}")
    private boolean maskPii;

    private DeepSeekModel(Builder builder) {
        this.apiUrl = StringUtils.hasText(builder.apiUrl) ? builder.apiUrl : DEFAULT_API_URL;
        this.apiKey = builder.apiKey;

        // 三档模型名：builder.modelName() 向后兼容（老配置 deepseek.model-name 作为主力档）
        this.mainModelName = firstNonBlank(builder.mainModelName, builder.modelName, "deepseek-chat");
        this.reasoningModelName = firstNonBlank(builder.reasoningModelName, null);
        this.cheapModelName = firstNonBlank(builder.cheapModelName, null);
        this.modelName = this.mainModelName;

        this.enableThinking = builder.enableThinking;
        this.reasoningEffort = StringUtils.hasText(builder.reasoningEffort) ? builder.reasoningEffort : "medium";
        this.tokenUsageRecorder = builder.tokenUsageRecorder;

        if (!StringUtils.hasText(apiKey)) {
            throw new IllegalStateException("DeepSeek API Key is required");
        }

        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(30))
                .readTimeout(Duration.ofSeconds(120))
                .writeTimeout(Duration.ofSeconds(30))
                .retryOnConnectionFailure(true)
                .build();

        CircuitBreakerConfig cbConfig = CircuitBreakerConfig.custom()
                .failureRateThreshold(50)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedNumberOfCallsInHalfOpenState(3)
                .build();
        this.breakerRegistry = CircuitBreakerRegistry.of(cbConfig);

        breakerFor(mainModelName);
        if (StringUtils.hasText(reasoningModelName)) breakerFor(reasoningModelName);
        if (StringUtils.hasText(cheapModelName)) breakerFor(cheapModelName);

        log.info("DeepSeekModel initialized: main={}, reasoning={}, cheap={}, thinking={}",
                mainModelName, reasoningModelName, cheapModelName, enableThinking);
    }

    // ================================================================
    // 模型档位选择 + 熔断 + 降级
    // ================================================================

    private static String firstNonBlank(String... candidates) {
        for (String s : candidates) {
            if (StringUtils.hasText(s)) return s;
        }
        return null;
    }

    private String resolveModelName(CallType callType) {
        if (callType == null) return mainModelName;
        return switch (callType) {
            case EVALUATION, PLAN -> reasoningModelName != null ? reasoningModelName : mainModelName;
            case ROUTING, SUMMARY -> cheapModelName != null ? cheapModelName : mainModelName;
            default -> mainModelName;
        };
    }

    private CircuitBreaker breakerFor(String model) {
        return breakers.computeIfAbsent(model, m -> breakerRegistry.circuitBreaker("deepseek-" + m));
    }

    private String selectModelWithFallback(CallType callType) {
        String model = resolveModelName(callType);
        CircuitBreaker cb = breakerFor(model);
        if (cb.getState() == CircuitBreaker.State.OPEN && !model.equals(mainModelName)) {
            CircuitBreaker mainCb = breakerFor(mainModelName);
            if (mainCb.getState() != CircuitBreaker.State.OPEN) {
                log.warn("模型 {} 熔断中，自动降级到 {}", model, mainModelName);
                return mainModelName;
            }
        }
        if (cb.getState() == CircuitBreaker.State.OPEN) {
            throw new ModelCircuitOpenException(
                    "DeepSeek circuit breaker is OPEN for model " + model);
        }
        return model;
    }

    //endregion

    //region 【B】同步调用

    // ================================================================
    // ChatModel 接口：同步
    // ================================================================

    @Override
    public ChatResponse doChat(ChatRequest request) {
        return doChat(request, CallType.MAIN_CHAT, null, null);
    }

    public ChatResponse doChat(ChatRequest request, CallType callType, String sessionId) {
        return doChat(request, callType, sessionId, null);
    }

    public ChatResponse doChat(ChatRequest request, CallType callType, String sessionId,
                               CancellationToken cancelToken) {
        String model = selectModelWithFallback(callType);
        CircuitBreaker cb = breakerFor(model);
        final String usedModel = model;
        return cb.executeSupplier(
                () -> doChatWithRetry(request, callType, sessionId, usedModel, cancelToken));
    }

    public ChatResponse doChatWithRetry(ChatRequest request, CallType callType, String sessionId,
                                        String model, CancellationToken cancelToken) {
        // 同步调用同样要对齐 traceId：合同审查等链路不会经过 streamChat 的入口自愈，
        // 且前置 span 结束可能清空 MDC，这里补一次，保证 [LLM] -->/<-- 能按 traceId 检索
        MdcContext.ensure();
        IOException lastException = null;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            if (cancelToken != null) cancelToken.throwIfCancelled();
            if (attempt > 0) {
                long backoffMs = 1000L * attempt;
                log.warn("DeepSeek retry {}/{} for model {}, backoff {}ms", attempt, MAX_RETRIES, model, backoffMs);
                try {
                    // 退避期间也要响应取消
                    long slept = 0;
                    while (slept < backoffMs) {
                        if (cancelToken != null) cancelToken.throwIfCancelled();
                        Thread.sleep(Math.min(200, backoffMs - slept));
                        slept += 200;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new ModelUnavailableException("Interrupted during retry backoff", e);
                }
            }
            try {
                return doChatOnce(request, callType, sessionId, model, cancelToken);
            } catch (RetryableException e) {
                lastException = e;
            }
        }
        throw new ModelUnavailableException(
                "DeepSeek call failed after " + MAX_RETRIES + " retries, model=" + model, lastException);
    }

    private ChatResponse doChatOnce(ChatRequest chatRequest, CallType callType, String sessionId, String model,
                                    CancellationToken cancelToken) throws RetryableException {
        if (cancelToken != null) cancelToken.throwIfCancelled();
        try {
            long requestStartMs = System.currentTimeMillis();
            JSONObject requestBody = buildChatRequestJson(chatRequest, callType, model, false);
            // 模型请求原文落盘（messages 全量）：排查“模型到底看到的是什么”
            logLlmRequest(callType, model, false, requestBody);
            Request httpRequest = new Request.Builder()
                    .url(apiUrl)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .post(RequestBody.create(requestBody.toJSONString(),
                            MediaType.parse("application/json; charset=utf-8")))
                    .build();

            // 用带超时的专用 client，并用 Call 便于取消时真正断开底层 socket
            OkHttpClient client = httpClient.newBuilder()
                    .readTimeout(Duration.ofSeconds(callType.getTimeoutSeconds()))
                    .build();
            Call call = client.newCall(httpRequest);
            // 注册取消钩子：一旦令牌被取消，立即 cancel OkHttp Call（关 socket）。
            // 用可摘除的 Runnable 而非 Thread 对象：调用结束必须 remove，
            // 否则监听器会随调用次数无限累积，且持有已完成的 Call 引用无法回收
            Runnable cancelHook = null;
            if (cancelToken != null) {
                cancelToken.throwIfCancelled();
                cancelHook = call::cancel;
                cancelToken.addCancelListener(cancelHook);
            }

            try (Response response = call.execute()) {
                if (cancelToken != null) cancelToken.throwIfCancelled();

                if (response.code() == 429 || response.code() >= 500) {
                    String body = response.body() != null ? response.body().string() : "";
                    log.warn("DeepSeek HTTP {} for model {}, retryable: {}", response.code(), model, body);
                    throw new RetryableException("HTTP " + response.code() + ": " + body);
                }
                if (!response.isSuccessful()) {
                    String body = response.body() != null ? response.body().string() : "";
                    log.error("DeepSeek API error: code={}, body={}", response.code(), body);
                    if (response.code() == 401 || response.code() == 403) {
                        throw new ModelUnavailableException("DeepSeek API auth error: " + body);
                    }
                    throw new ModelUnavailableException("DeepSeek API error " + response.code() + ": " + body);
                }
                String responseBody = response.body() != null ? response.body().string() : "{}";
                // 模型响应原文落盘，替代原先仅在 DEBUG 才可见的写法
                logLlmResponse(callType, model, false,
                        System.currentTimeMillis() - requestStartMs, -1, responseBody, 0);
                return parseResponse(responseBody, callType, sessionId, model);
            } finally {
                if (cancelHook != null) {
                    cancelToken.removeCancelListener(cancelHook);
                }
            }
        } catch (IOException e) {
            // 取消时的 IOException 统一翻译成 CancelledException，外层能识别
            if (cancelToken != null && cancelToken.isCancelled()) {
                throw new CancellationToken.CancelledException("请求已取消");
            }
            throw new RetryableException("Network error calling DeepSeek model " + model, e);
        }
    }

    //endregion

    //region 【C】SSE 流式调用

    // ================================================================
    // 流式：streamChat
    // ================================================================

    public void streamChat(ChatRequest chatRequest, CallType callType, IStreamChatCallback callback) {
        streamChat(chatRequest, callType, callback, null);
    }

    /**
     * 流式调用：阻塞直到本轮 SSE 结束（或超时/出错/被取消）。
     * 传入非 null 的 cancelToken 时：
     * <ul>
     *   <li>每个 SSE 事件前都会检查取消，取消后立即 cancel EventSource 断开连接；</li>
     *   <li>等待超时阶段每 200ms 检查一次取消，避免 await 时僵住；</li>
     *   <li>错误回调用 {@link CancellationToken.CancelledException}，调用方可识别。</li>
     * </ul>
     */
    public void streamChat(ChatRequest chatRequest, CallType callType,
                           IStreamChatCallback callback, CancellationToken cancelToken) {
        String model = selectModelWithFallback(callType);
        if (cancelToken != null) cancelToken.throwIfCancelled();
        // 调用线程上对齐 traceId（有 CTX 就自愈），保证 [LLM] --> 能直接按 traceId 检索
        MdcContext.ensure();

        final CountDownLatch done = new CountDownLatch(1);
        final AtomicBoolean finished = new AtomicBoolean(false);
        final List<ToolExecutionRequest.Builder> toolBuilders = new ArrayList<>();
        final List<StringBuilder> argBuffers = new ArrayList<>();
        final long timeoutSec = callType.getTimeoutSeconds();
        // 流式调用发生在工具执行/Agent 线程上，会话上下文已由 resetToolsForSession 写入；
        // 取不到时退回 null（token 指标记 unknown，不影响主流程）
        final String sessionId = ToolCallGuard.getCurrentSession();
        final StringBuilder contentBuffer = new StringBuilder();
        final long[] firstTokenAt = {0};
        final long requestStartMs = System.currentTimeMillis();

        final AtomicReference<EventSource> sourceRef = new AtomicReference<>();
        final AtomicReference<OkHttpClient> clientRef = new AtomicReference<>();

        // OkHttp 的网络/调度线程上没有 MDC 与追溯上下文：回调里落盘的日志（[LLM] <--、
        // 超时/失败原因）会丢 traceId。这里把父线程快照带过去，每个回调内绑定、结束即解除，
        // 线程复用也不会把上一条请求的 traceId 泄漏给下一条。
        final String parentTraceId = MdcContext.traceId();
        final Object parentTraceCtx = ReviewTrace.captureCtx();

        try {
            JSONObject reqBody = buildChatRequestJson(chatRequest, callType, model, true);
            // 流式请求与同步路径同口径落盘：排查“流式下模型到底看到了什么”
            logLlmRequest(callType, model, true, reqBody);
            Request httpReq = new Request.Builder()
                    .url(apiUrl)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .post(RequestBody.create(reqBody.toJSONString(),
                            MediaType.parse("application/json; charset=utf-8")))
                    .build();

            OkHttpClient streamClient = httpClient.newBuilder()
                    .readTimeout(Duration.ofSeconds(timeoutSec))
                    .callTimeout(Duration.ZERO)
                    .build();
            clientRef.set(streamClient);

            EventSource source = EventSources.createFactory(streamClient).newEventSource(
                    httpReq, new EventSourceListener() {

                        /** 回调线程上挂上父线程的 traceId 与追溯上下文。 */
                        private void bindTrace() {
                            MdcContext.bind(parentTraceId);
                            ReviewTrace.restoreCtx(parentTraceCtx);
                        }

                        /** 回调结束即解除绑定，避免 OkHttp 线程复用时污染其他请求。 */
                        private void releaseTrace() {
                            MdcContext.unbind();
                            ReviewTrace.releaseCtx();
                        }

                        @Override
                        public void onOpen(EventSource es, Response response) {
                            bindTrace();
                            try {
                                if (cancelToken != null && cancelToken.isCancelled()) {
                                    es.cancel();
                                    if (finished.compareAndSet(false, true)) {
                                        callback.onError(new CancellationToken.CancelledException("请求已取消"));
                                        done.countDown();
                                    }
                                }
                            } finally {
                                releaseTrace();
                            }
                        }

                        @Override
                        public void onEvent(EventSource es, String id, String type, String data) {
                            bindTrace();
                            try {
                                handleEvent(es, id, type, data);
                            } finally {
                                releaseTrace();
                            }
                        }

                        /** onEvent 的实际处理：拆出来是为了用 try/finally 包住所有 return 路径。 */
                        private void handleEvent(EventSource es, String id, String type, String data) {
                            // 每个 chunk 都先检查取消
                            if (cancelToken != null && cancelToken.isCancelled()) {
                                es.cancel();
                                if (finished.compareAndSet(false, true)) {
                                    callback.onError(new CancellationToken.CancelledException("请求已取消"));
                                    done.countDown();
                                }
                                return;
                            }
                            if ("[DONE]".equals(data)) {
                                if (finished.compareAndSet(false, true)) {
                                    finishStream(done, callback, toolBuilders, argBuffers, model, sessionId, callType,
                                            contentBuffer, requestStartMs, firstTokenAt);
                                }
                                return;
                            }
                            try {
                                JSONObject chunk = JSON.parseObject(data);
                                if (chunk.containsKey("usage") && tokenUsageRecorder != null) {
                                    recordTokenUsage(chunk, callType, sessionId);
                                }
                                JSONArray choices = chunk.getJSONArray("choices");
                                if (choices == null || choices.isEmpty()) return;
                                JSONObject delta = choices.getJSONObject(0).getJSONObject("delta");
                                if (delta == null) return;

//                                Object reasoning = delta.get("reasoning_content");
//                                if (reasoning != null && !reasoning.toString().isBlank()) {
//                                    callback.onToken(reasoning.toString());
//                                }
                                Object contentVal = delta.get("content");
                                if (contentVal != null && !contentVal.toString().isBlank()) {
                                    if (firstTokenAt[0] == 0) {
                                        firstTokenAt[0] = System.currentTimeMillis();
                                    }
                                    contentBuffer.append(contentVal);
                                    callback.onToken(contentVal.toString());
                                }
                                JSONArray arr = delta.getJSONArray("tool_calls");
                                if (arr == null) return;
                                for (int i = 0; i < arr.size(); i++) {
                                    JSONObject item = arr.getJSONObject(i);
                                    int index = item.containsKey("index") ? item.getIntValue("index") : 0;
                                    while (index >= toolBuilders.size()) {
                                        toolBuilders.add(ToolExecutionRequest.builder());
                                        argBuffers.add(new StringBuilder());
                                    }
                                    ToolExecutionRequest.Builder tb = toolBuilders.get(index);
                                    StringBuilder args = argBuffers.get(index);
                                    Object idVal = item.get("id");
                                    if (idVal != null) tb.id(idVal.toString());
                                    JSONObject func = item.getJSONObject("function");
                                    if (func != null) {
                                        Object nameVal = func.get("name");
                                        if (nameVal != null) tb.name(nameVal.toString());
                                        Object argVal = func.get("arguments");
                                        if (argVal != null) args.append(argVal);
                                    }
                                }
                            } catch (Exception e) {
                                log.warn("解析 SSE chunk 失败: {}", data, e);
                            }
                        }

                        @Override
                        public void onClosed(EventSource es) {
                            bindTrace();
                            try {
                                if (finished.compareAndSet(false, true)) {
                                    finishStream(done, callback, toolBuilders, argBuffers, model, sessionId, callType,
                                            contentBuffer, requestStartMs, firstTokenAt);
                                }
                            } finally {
                                releaseTrace();
                            }
                        }

                        @Override
                        public void onFailure(EventSource es, Throwable t, Response response) {
                            bindTrace();
                            try {
                                if (!finished.compareAndSet(false, true)) return;
                                // 流式失败同样落盘，保证“模型返回了啥/为什么失败”可查
                                log.warn("[LLM] <-- traceId={} model={} callType={} stream=true cost={}ms error={}",
                                        MdcContext.traceId(), model, callType,
                                        System.currentTimeMillis() - requestStartMs,
                                        t != null ? t.toString() : "SSE 连接中断");
                                // 如果是被我们主动 cancel 的，且令牌已取消，回调取消而非错误
                                if (cancelToken != null && cancelToken.isCancelled()) {
                                    callback.onError(new CancellationToken.CancelledException("请求已取消"));
                                } else {
                                    breakerFor(model).onError(0, TimeUnit.NANOSECONDS, t != null ? t : new IOException("SSE 连接中断"));
                                    callback.onError(t != null ? t : new IOException("SSE 连接中断"));
                                }
                                done.countDown();
                            } finally {
                                releaseTrace();
                            }
                        }
                    });
            sourceRef.set(source);

            // 等待结束，期间每 200ms 检查一次取消
            long deadline = System.currentTimeMillis() + (timeoutSec + 5L) * 1000L;
            while (System.currentTimeMillis() < deadline) {
                if (done.await(200, TimeUnit.MILLISECONDS)) return;
                if (cancelToken != null && cancelToken.isCancelled()) {
                    EventSource es = sourceRef.get();
                    if (es != null) es.cancel();
                    if (finished.compareAndSet(false, true)) {
                        callback.onError(new CancellationToken.CancelledException("请求已取消"));
                        done.countDown();
                    }
                    return;
                }
            }
            // 超时
            EventSource es = sourceRef.get();
            if (es != null) es.cancel();
            if (finished.compareAndSet(false, true)) {
                callback.onError(new ModelUnavailableException(
                        "流式响应超时（" + (timeoutSec + 5) + " 秒未结束），model=" + model));
                done.countDown();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (finished.compareAndSet(false, true)) {
                callback.onError(e);
                done.countDown();
            }
        } catch (Exception e) {
            if (finished.compareAndSet(false, true)) {
                callback.onError(e);
                done.countDown();
            }
        }
    }

    private void finishStream(CountDownLatch done, IStreamChatCallback callback,
                              List<ToolExecutionRequest.Builder> builders, List<StringBuilder> argBuffers,
                              String model, String sessionId, CallType callType,
                              StringBuilder content, long startMs, long[] firstTokenAt) {
        List<ToolExecutionRequest> toolCalls = new ArrayList<>();
        for (int i = 0; i < builders.size(); i++) {
            builders.get(i).arguments(argBuffers.get(i).toString());
            ToolExecutionRequest req = builders.get(i).build();
            if (req.name() != null && !req.name().isBlank()) {
                toolCalls.add(req);
            }
        }
        // 流式完整响应（含工具调用）落盘：与同步路径同一 helper 控制 full/summary/off
        logLlmResponse(callType, model, true,
                System.currentTimeMillis() - startMs,
                firstTokenAt[0] > 0 ? firstTokenAt[0] - startMs : -1,
                content == null ? "" : content.toString(), toolCalls.size());
        breakerFor(model).onSuccess(0, TimeUnit.NANOSECONDS);
        if (!toolCalls.isEmpty()) {
            callback.onCompleteToolCalls(toolCalls);
        }
        callback.onComplete();
        done.countDown();
    }

    //endregion

    //region 【D】请求构建与报文日志

    // ================================================================
    // LLM 报文日志（均由 agent.trace.llm-payload 控制：full | summary | off）
    // ================================================================

    private boolean llmPayloadOff() {
        return "off".equalsIgnoreCase(llmPayloadMode);
    }

    private boolean llmPayloadFull() {
        return !llmPayloadOff() && !"summary".equalsIgnoreCase(llmPayloadMode);
    }

    /** 请求原文落盘；summary 模式只记结构摘要，避免生产日志被 prompt 全量撑爆。 */
    private void logLlmRequest(CallType callType, String model, boolean stream, JSONObject body) {
        if (llmPayloadOff()) return;
        if (llmPayloadFull()) {
            log.info("[LLM] --> traceId={} model={} callType={} stream={} request={}",
                    MdcContext.traceId(), model, callType, stream, maskIfNeeded(body.toJSONString()));
        } else {
            JSONArray messages = body.getJSONArray("messages");
            JSONArray tools = body.getJSONArray("tools");
            log.info("[LLM] --> traceId={} model={} callType={} stream={} messages={} chars={} tools={}",
                    MdcContext.traceId(), model, callType, stream,
                    messages == null ? 0 : messages.size(),
                    messages == null ? 0 : messages.toJSONString().length(),
                    tools == null ? 0 : tools.size());
        }
    }

    /** 响应原文落盘；summary 模式只记长度与工具调用数。firstTokenMs<0 表示非流式/未统计。 */
    private void logLlmResponse(CallType callType, String model, boolean stream,
                                long costMs, long firstTokenMs, String content, int toolCallCount) {
        if (llmPayloadOff()) return;
        String safe = content == null ? "" : content;
        if (llmPayloadFull()) {
            log.info("[LLM] <-- traceId={} model={} callType={} stream={} cost={}ms firstToken={}ms toolCalls={} response={}",
                    MdcContext.traceId(), model, callType, stream, costMs, firstTokenMs, toolCallCount, maskIfNeeded(safe));
        } else {
            log.info("[LLM] <-- traceId={} model={} callType={} stream={} cost={}ms firstToken={}ms toolCalls={} len={}",
                    MdcContext.traceId(), model, callType, stream, costMs, firstTokenMs, toolCallCount, safe.length());
        }
    }

    /** 按开关对日志文本做 PII 掩码。 */
    private String maskIfNeeded(String s) {
        return maskPii ? LogSanitizer.mask(s) : s;
    }

    // ================================================================
    // 请求体构造
    // ================================================================

    private JSONObject buildChatRequestJson(ChatRequest request, CallType callType, String model, boolean stream) {
        JSONObject root = new JSONObject();
        root.put("model", model);
        root.put("stream", stream);
        if (stream) {
            root.put("stream_options", new JSONObject().fluentPut("include_usage", true));
        }
        root.put("max_tokens", callType.getMaxTokens());

        // 温度按调用类型区分：聊天（MAIN_CHAT）保留 0.3 的措辞自然度；
        // 合同审查（CONTRACT_REVIEW）压到 0，保证同一份合同多次审查结论一致（解决“同样的合同结果不同”）。
        double temperature = 0.3; // 默认值
        if (callType == CallType.CONTRACT_REVIEW) {
            temperature = 0.0; // 合同审查：可复现优先
        } else if (callType == CallType.EVALUATION || callType == CallType.PLAN) {
            temperature = 0.1; // 极低温度，保证客观严谨
        }

        root.put("temperature", temperature);

        boolean cheap = callType == CallType.ROUTING || callType == CallType.SUMMARY;
        if (enableThinking && !cheap) {
            JSONObject thinking = new JSONObject();
            thinking.put("type", "enabled");
            thinking.put("budget_tokens", Math.max(1024, Math.min(callType.getMaxTokens() * 2 / 3, 8192)));
            root.put("thinking", thinking);
            if (StringUtils.hasText(reasoningEffort)) {
                root.put("reasoning_effort", reasoningEffort);
            }
        }

        JSONArray messages = new JSONArray();
        for (ChatMessage msg : request.messages()) {
            messages.add(messageToJson(msg));
        }
        root.put("messages", messages);

        if (request.toolSpecifications() != null && !request.toolSpecifications().isEmpty()) {
            JSONArray tools = new JSONArray();
            for (ToolSpecification spec : request.toolSpecifications()) {
                JSONObject tool = new JSONObject();
                tool.put("type", "function");
                JSONObject func = new JSONObject();
                func.put("name", spec.name());
                if (StringUtils.hasText(spec.description())) func.put("description", spec.description());
                if (spec.parameters() != null) func.put("parameters", serializeSchema(spec.parameters()));
                tool.put("function", func);
                tools.add(tool);
            }
            root.put("tools", tools);
            root.put("tool_choice", "auto");
        }
        return root;
    }

    private JSONObject messageToJson(ChatMessage msg) {
        JSONObject json = new JSONObject();
        if (msg instanceof SystemMessage sys) {
            json.put("role", "system");
            json.put("content", sys.text());
        } else if (msg instanceof UserMessage user) {
            json.put("role", "user");
            json.put("content", user.singleText());
        } else if (msg instanceof AiMessage ai) {
            json.put("role", "assistant");
            if (ai.hasToolExecutionRequests()) {
                JSONArray toolCalls = new JSONArray();
                for (ToolExecutionRequest req : ai.toolExecutionRequests()) {
                    JSONObject tc = new JSONObject();
                    tc.put("id", req.id());
                    tc.put("type", "function");
                    JSONObject func = new JSONObject();
                    func.put("name", req.name());
                    func.put("arguments", req.arguments());
                    tc.put("function", func);
                    toolCalls.add(tc);
                }
                json.put("content", ai.text() == null ? "" : ai.text());
                json.put("tool_calls", toolCalls);
            } else {
                json.put("content", ai.text() == null ? "" : ai.text());
            }
        } else if (msg instanceof ToolExecutionResultMessage tool) {
            json.put("role", "tool");
            json.put("tool_call_id", tool.id());
            json.put("content", tool.text());
        } else {
            json.put("role", "user");
            json.put("content", msg.type().name());
        }
        return json;
    }

    private JSONObject serializeSchema(JsonObjectSchema schema) {
        JSONObject result = new JSONObject();
        result.put("type", "object");
        JSONObject properties = new JSONObject();
        if (schema.properties() != null) {
            for (var entry : schema.properties().entrySet()) {
                properties.put(entry.getKey(), serializeSchemaElement(entry.getValue()));
            }
        }
        result.put("properties", properties);
        if (schema.required() != null && !schema.required().isEmpty()) {
            JSONArray required = new JSONArray();
            required.addAll(schema.required());
            result.put("required", required);
        }
        return result;
    }

    private JSONObject serializeSchemaElement(JsonSchemaElement element) {
        JSONObject obj = new JSONObject();
        if (element instanceof JsonStringSchema s) {
            obj.put("type", "string");
            if (s.description() != null) obj.put("description", s.description());
        } else if (element instanceof JsonIntegerSchema s) {
            obj.put("type", "integer");
            if (s.description() != null) obj.put("description", s.description());
        } else if (element instanceof JsonNumberSchema s) {
            obj.put("type", "number");
            if (s.description() != null) obj.put("description", s.description());
        } else if (element instanceof JsonBooleanSchema s) {
            obj.put("type", "boolean");
            if (s.description() != null) obj.put("description", s.description());
        } else if (element instanceof JsonArraySchema s) {
            obj.put("type", "array");
            if (s.description() != null) obj.put("description", s.description());
            if (s.items() != null) obj.put("items", serializeSchemaElement(s.items()));
        } else if (element instanceof JsonObjectSchema s) {
            return serializeSchema(s);
        } else if (element instanceof JsonEnumSchema s) {
            obj.put("type", "string");
            JSONArray enumValues = new JSONArray();
            enumValues.addAll(s.enumValues());
            obj.put("enum", enumValues);
            if (s.description() != null) obj.put("description", s.description());
        } else {
            obj.put("type", "string");
        }
        return obj;
    }

    //endregion

    //region 【E】响应解析、用量与资源释放

    // ================================================================
    // 响应解析
    // ================================================================

    private ChatResponse parseResponse(String body, CallType callType, String sessionId, String model) {
        JSONObject resp = JSON.parseObject(body);
        if (resp.containsKey("error")) {
            JSONObject err = resp.getJSONObject("error");
            String msg = err != null ? err.getString("message") : "unknown error";
            throw new ModelUnavailableException("DeepSeek API error: " + msg);
        }
        if (tokenUsageRecorder != null) recordTokenUsage(resp, callType, sessionId);

        JSONArray choices = resp.getJSONArray("choices");
        if (choices == null || choices.isEmpty()) {
            throw new ModelUnavailableException("Empty choices from DeepSeek model " + model);
        }
        JSONObject first = choices.getJSONObject(0);
        JSONObject message = first.getJSONObject("message");
        if (message == null) {
            throw new ModelUnavailableException("No message in DeepSeek response, model=" + model);
        }

        String reasoning = message.getString("reasoning_content");
        if (StringUtils.hasText(reasoning) && log.isDebugEnabled()) {
            log.debug("DeepSeek reasoning(model={}): {}...", model, reasoning.substring(0, Math.min(100, reasoning.length())));
        }

        String content = message.getString("content");
        if (!StringUtils.hasText(content)) content = "";

        List<ToolExecutionRequest> toolCalls = new ArrayList<>();
        JSONArray toolCallsArr = message.getJSONArray("tool_calls");
        if (toolCallsArr != null && !toolCallsArr.isEmpty()) {
            for (int i = 0; i < toolCallsArr.size(); i++) {
                JSONObject tc = toolCallsArr.getJSONObject(i);
                JSONObject func = tc.getJSONObject("function");
                if (func == null) continue;
                toolCalls.add(ToolExecutionRequest.builder()
                        .id(tc.getString("id"))
                        .name(func.getString("name"))
                        .arguments(func.getString("arguments"))
                        .build());
            }
        }

        AiMessage aiMessage = toolCalls.isEmpty()
                ? AiMessage.aiMessage(content)
                : AiMessage.aiMessage(content, toolCalls);

        String finishStr = first.getString("finish_reason");
        FinishReason finish = "tool_calls".equals(finishStr) ? FinishReason.TOOL_EXECUTION
                : "length".equals(finishStr) ? FinishReason.LENGTH
                : FinishReason.STOP;

        // 解析 usage（如果 API 返回了的话）
        Integer promptTokens = null;
        Integer completionTokens = null;
        JSONObject usage = resp.getJSONObject("usage");
        if (usage != null) {
            promptTokens = usage.getInteger("prompt_tokens");
            completionTokens = usage.getInteger("completion_tokens");
        }

        ChatResponseMetadata.Builder metaBuilder = ChatResponseMetadata.builder()
                .modelName(model)
                .finishReason(finish);
        if (promptTokens != null && completionTokens != null) {
            metaBuilder.tokenUsage(new TokenUsage(promptTokens, completionTokens));
        }

        return ChatResponse.builder()
                .aiMessage(aiMessage)
                .metadata(metaBuilder.build())
                .build();
    }

    private void recordTokenUsage(JSONObject resp, CallType callType, String sessionId) {
        try {
            JSONObject usage = resp.getJSONObject("usage");
            if (usage == null) return;
            int prompt = usage.getIntValue("prompt_tokens", 0);
            int completion = usage.getIntValue("completion_tokens", 0);
            if (prompt + completion <= 0) return;
            tokenUsageRecorder.record(sessionId, modelName, callType, prompt, completion);
        } catch (Exception e) {
            log.warn("Failed to record token usage", e);
        }
    }

    @PreDestroy
    public void shutdown() {
        if (httpClient != null) {
            httpClient.dispatcher().executorService().shutdown();
            httpClient.connectionPool().evictAll();
        }
    }

    private static class RetryableException extends IOException {
        RetryableException(String msg) { super(msg); }
        RetryableException(String msg, Throwable cause) { super(msg, cause); }
    }

    //endregion

    //region 【F】Builder

    public static Builder builder() { return new Builder(); }

    public static class Builder {
        private String apiUrl;
        private String apiKey;
        private String modelName;
        private String mainModelName;
        private String reasoningModelName;
        private String cheapModelName;
        private boolean enableThinking;
        private String reasoningEffort;
        private TokenUsageRecorder tokenUsageRecorder;

        public Builder apiUrl(String apiUrl) { this.apiUrl = apiUrl; return this; }
        public Builder apiKey(String apiKey) { this.apiKey = apiKey; return this; }
        public Builder modelName(String modelName) { this.modelName = modelName; return this; }
        public Builder mainModelName(String n) { this.mainModelName = n; return this; }
        public Builder reasoningModelName(String n) { this.reasoningModelName = n; return this; }
        public Builder cheapModelName(String n) { this.cheapModelName = n; return this; }
        public Builder enableThinking(boolean v) { this.enableThinking = v; return this; }
        public Builder reasoningEffort(String v) { this.reasoningEffort = v; return this; }
        public Builder tokenUsageRecorder(TokenUsageRecorder r) { this.tokenUsageRecorder = r; return this; }

        public DeepSeekModel build() { return new DeepSeekModel(this); }
    }

    //endregion

}
