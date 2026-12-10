package com.zlh.aiagent.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zlh.aiagent.data.common.AgentSession;
import com.zlh.aiagent.data.common.Citation;
import com.zlh.aiagent.data.common.RetrievalResult;
import com.zlh.aiagent.data.common.http.AgentResponse;
import com.zlh.aiagent.data.common.http.ChatMessageRequest;
import com.zlh.aiagent.instances.IAgentStreamCallback;
import com.zlh.aiagent.service.common.CodeAgentLoopService;
import com.zlh.aiagent.service.common.IdempotencyService;
import com.zlh.aiagent.service.common.SessionManager;
import com.zlh.aiagent.tools.AgentTools;
import com.zlh.aiagent.utils.CancellationToken;
import com.zlh.aiagent.utils.MdcContext;
import com.zlh.aiagent.utils.UserContext;
import com.zlh.aiagent.utils.LogSanitizer;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.milvus.v2.client.MilvusClientV2;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.RejectedExecutionException;

@Slf4j
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    @Autowired
    private AgentTools agentTools;

    private final CodeAgentLoopService agentLoopService;
    private final SessionManager sessionManager;
    private final IdempotencyService idempotencyService;
    private final RateLimiter rateLimiter;
    /** SSE 专用受管线程池，避免每次请求裸 new Thread */
    private final ThreadPoolTaskExecutor sseExecutor;
    /** 幂等结果缓存/回放用的 JSON 编解码器 */
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ChatController(CodeAgentLoopService agentLoopService,
                          SessionManager sessionManager,
                          IdempotencyService idempotencyService,
                          RateLimiterRegistry rateLimiterRegistry,
                          @Qualifier("sseExecutor") ThreadPoolTaskExecutor sseExecutor) {
        this.agentLoopService = agentLoopService;
        this.sessionManager = sessionManager;
        this.idempotencyService = idempotencyService;
        this.rateLimiter = rateLimiterRegistry.rateLimiter("chat");
        this.sseExecutor = sseExecutor;
    }

    /**
     * 统一对话入口。
     * 如果请求中不带 sessionId，则自动生成一个新的；
     * 如果带 sessionId，则在原会话基础上继续多轮对话。
     */
    @PostMapping
    public ResponseEntity<?> chat(@Valid @RequestBody ChatMessageRequest request) {
        long start = System.currentTimeMillis();

        // 幂等：同一 requestId 在 TTL 内只执行一次；已完成的重试直接回放首次结果
        String idemKey = IdempotencyService.key("chat:sync", request.getRequestId());
        if (idemKey != null) {
            IdempotencyService.Claim claim = idempotencyService.claim(idemKey);
            if (!claim.acquired()) {
                if (claim.alreadyDone() && claim.cachedPayload() != null) {
                    try {
                        Map<String, Object> cached = objectMapper.readValue(
                                claim.cachedPayload(), new TypeReference<Map<String, Object>>() {});
                        cached.put("deduplicated", true);
                        log.info("[chat] 幂等回放: requestId={}", request.getRequestId());
                        return ResponseEntity.ok(cached);
                    } catch (Exception e) {
                        log.warn("[chat] 幂等结果反序列化失败，拒绝重复请求: {}", e.getMessage());
                    }
                }
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                        "success", false,
                        "deduplicated", true,
                        "error", "相同请求正在处理中，请勿重复提交"));
            }
        }

        try {
            Map<String, Object> response = RateLimiter.decorateSupplier(rateLimiter, () -> {
                String sessionId = request.getSessionId();
                boolean isNewSession = (sessionId == null || sessionId.isBlank());

                // 如果是新会话，提前生成一个，方便最后返回给前端
                if (isNewSession) {
                    sessionId = "session-" + UUID.randomUUID().toString().substring(0, 8);
                }

                log.info("[chat] 收到对话请求: session={}, message={}", sessionId, abbreviate(LogSanitizer.mask(request.getMessage()), 200));

                // 执行 Agent 逻辑
                String aiResponse = agentLoopService.execute(sessionId, request.getMessage());

                // 获取最新会话状态
                AgentSession session = sessionManager.getSession(sessionId);
                Map<String, Object> result = new HashMap<>();
                result.put("success", true);
                result.put("sessionId", sessionId); // 返回 sessionId，前端下次请求时带上
                result.put("response", aiResponse);
                result.put("costMs", System.currentTimeMillis() - start);
                if (session != null) {
                    result.put("messageCount", session.getMessages().size());
                }
                return result;
            }).get();

            if (idemKey != null) {
                try {
                    idempotencyService.complete(idemKey, objectMapper.writeValueAsString(response));
                } catch (Exception e) {
                    // 缓存失败不影响本次结果，但释放占用，避免后续重试被误拦截
                    idempotencyService.release(idemKey);
                    log.warn("[chat] 幂等结果缓存失败: {}", e.getMessage());
                }
            }
            return ResponseEntity.ok(response);

        } catch (RequestNotPermitted e) {
            // 限流未真正执行，释放幂等占用，允许重试
            idempotencyService.release(idemKey);
            log.warn("触发限流保护");
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", "1")
                    .body(Map.of("success", false, "error", "请求过于频繁，请稍后再试"));
        } catch (Exception e) {
            // 执行失败/被取消：释放占用，客户端可用同一 requestId 重试
            idempotencyService.release(idemKey);
            log.error("对话执行失败", e);
            boolean isCancelled = e instanceof CancellationToken.CancelledException;
            return ResponseEntity.status(isCancelled ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("success", !isCancelled, "cancelled", isCancelled, "error", e.getMessage()));
        }
    }

    /**
     * 带引用的对话接口。
     */
    @PostMapping("/citations")
    public AgentResponse chatWithCitations(@Valid @RequestBody ChatMessageRequest req) {
        String sessionId = req.getSessionId() != null && !req.getSessionId().isBlank()
                ? req.getSessionId()
                : UUID.randomUUID().toString();
        log.info("[chat] 收到带引用对话请求: session={}, message={}", sessionId, abbreviate(LogSanitizer.mask(req.getMessage()), 200));
        try {
            return agentLoopService.executeWithCitations(sessionId, req.getMessage());
        } catch (CancellationToken.CancelledException ce) {
            return AgentResponse.builder()
                    .content("请求已被取消")
                    .sessionId(sessionId)
                    .cancelled(true)
                    .executionTimeMs(0)
                    .build();
        } catch (Exception e) {
            log.error("带引用对话执行失败", e);
            return AgentResponse.builder()
                    .content("处理失败：" + e.getMessage())
                    .sessionId(sessionId)
                    .cancelled(false)
                    .executionTimeMs(0)
                    .build();
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE + ";charset=UTF-8")
    public SseEmitter streamChat(@RequestParam String message,
                                 @RequestParam(required = false) String sessionId,
                                 @RequestParam(required = false) String requestId) {
        if(sessionId == null || sessionId.isBlank()){
            sessionId = "session-" + UUID.randomUUID().toString().substring(0,8);
        }
        String finalSessionId = sessionId;
        log.info("[chat] 收到流式对话请求: session={}, message={}, requestId={}",
                finalSessionId, abbreviate(LogSanitizer.mask(message), 200), requestId);

        // 幂等单飞：同一 requestId 在途时直接拒绝，避免双击/重试造成双倍 token
        String idemKey = IdempotencyService.key("chat:stream", requestId);
        if (idemKey != null && !idempotencyService.claim(idemKey).acquired()) {
            log.info("[chat] 重复流式请求已拦截: session={}, requestId={}", finalSessionId, requestId);
            SseEmitter duplicate = new SseEmitter(10_000L);
            try {
                duplicate.send(SseEmitter.event().name("meta")
                        .data("{\"sessionId\":\"" + escapeJson(finalSessionId) + "\"}", MediaType.APPLICATION_JSON));
                duplicate.send(SseEmitter.event().name("error")
                        .data("{\"msg\":\"相同请求正在处理中，请勿重复提交\"}", MediaType.APPLICATION_JSON));
            } catch (Exception ignore) {
            }
            duplicate.complete();
            return duplicate;
        }

        SseEmitter emitter = new SseEmitter(300_000L);

        // 客户端断开/超时/出错时，自动取消后端正在执行的请求
        Runnable cancelTask = () -> agentLoopService.cancelBySession(finalSessionId);
        emitter.onTimeout(cancelTask);
        emitter.onError(t -> cancelTask.run());
        // 不再注册 onCompletion：正常 complete() 同样会触发，会误取消同 session 的后续请求

        // 首帧返回sessionId给前端，方便后续取消
        try {
            emitter.send(SseEmitter.event().name("meta")
                    .data("{\"sessionId\":\"" + escapeJson(finalSessionId) + "\"}", MediaType.APPLICATION_JSON));
        } catch (IOException e) {
            emitter.complete();
            // 首帧未发出：本次流实际未开始，释放单飞锁允许重试
            idempotencyService.release(idemKey);
            return emitter;
        }

        String finalSessionId1 = sessionId;
        // SSE 子线程没有 JWT 的 ThreadLocal，先快照用户/租户上下文，子线程内恢复；
        // 否则知识库工具与法务子 Agent 会落到 default 租户
        Long ctxUserId = UserContext.getUserId();
        String ctxUsername = UserContext.getUsername();
        String ctxRole = UserContext.getRole();
        String ctxTenant = UserContext.getTenantId();
        // 用 MdcContext.wrap 包装：在请求线程（此处）即快照 MDC，SSE 子线程执行时恢复，
        // 使 sse-chat-* 线程里打印的每一行日志都带上同一个 traceId；
        // 交给受管线程池执行，避免每次请求裸 new Thread
        try {
            sseExecutor.execute(MdcContext.wrap(() -> {
            try {
                UserContext.set(ctxUserId, ctxUsername, ctxRole, ctxTenant);
                agentLoopService.streamExecute(finalSessionId, message, new IAgentStreamCallback() {
                    private final ObjectMapper mapper = new ObjectMapper();
                    @Override
                    public void onToken(String token) {
                        try {
                            emitter.send(SseEmitter.event().name("token").data(token, MediaType.TEXT_PLAIN));
                        } catch (Exception e) {
                            log.debug("SSE token发送失败，客户端可能已断开: {}", e.getMessage());
                            emitter.complete();
                        }
                    }
                    @Override
                    public void onEvent(String eventName, String data) {
                        try {
                            emitter.send(SseEmitter.event().name(eventName).data(data, MediaType.TEXT_PLAIN));
                        } catch (Exception e) {
                            log.warn("sse send event error", e);
                        }
                    }
                    @Override
                    public void onToolCalls(List<ToolExecutionRequest> toolExecutionRequests) {
                        try {
                            String json = mapper.writeValueAsString(toolExecutionRequests);
                            emitter.send(SseEmitter.event().name("tool_calls").data(json, MediaType.APPLICATION_JSON));
                        } catch (Exception e) {
                            log.warn("sse send tool_calls error", e);
                        }
                    }
                    @Override
                    public void onDone(String fullText) {
                        try {
                            // 只提取本轮正文 [ref:...] 真正引用到的法条，与同步接口口径一致
                            List<Citation> citations = agentLoopService.extractCitations(finalSessionId1, fullText);
                            log.info("[chat] 推送引用: session={}, count={}", finalSessionId1, citations.size());

                            // 把引用和完成信号一起通过 result 事件推给前端
                            Map<String, Object> resultData = new HashMap<>();
                            resultData.put("citations", citations);

                            String json = mapper.writeValueAsString(resultData);
                            emitter.send(SseEmitter.event().name("result").data(json, MediaType.APPLICATION_JSON));

                            // 最后发 done 信号
                            emitter.send(SseEmitter.event().name("done").data("{\"ok\":true}", MediaType.APPLICATION_JSON));
                            emitter.complete();
                            // 只清理本会话的引用缓存，避免误伤并发中的其他会话
                            agentTools.clearCitationCache(finalSessionId1);
                        } catch (Exception e) {
                            log.error("推送最终引用失败", e);
                            emitter.complete();
                            agentTools.clearCitationCache(finalSessionId1);
                        }
                    }
                    @Override
                    public void onError(Throwable e) {
                        log.error("agent stream error", e);
                        boolean isCancelled = e instanceof CancellationToken.CancelledException;
                        String eventName = isCancelled ? "cancelled" : "error";
                        try {
                            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                            emitter.send(SseEmitter.event().name(eventName)
                                    .data("{\"msg\":\"" + escapeJson(msg) + "\"}", MediaType.APPLICATION_JSON));
                        } catch (Exception ignore) {}
                        emitter.complete();
                    }
                });
            }catch (Exception ex){
                try {
                    emitter.send(SseEmitter.event().name("error")
                            .data("{\"msg\":\"" + escapeJson(ex.getMessage()) + "\"}", MediaType.APPLICATION_JSON));
                } catch (Exception ignore) {}
                emitter.complete();
            } finally {
                UserContext.clear();
                // 单飞锁只保护“在途”阶段：结束后释放，允许用户主动重新发起
                idempotencyService.release(idemKey);
            }
            }));
        } catch (RejectedExecutionException ree) {
            // 线程池队列已满：回错误事件并结束，避免请求悬挂
            idempotencyService.release(idemKey);
            log.warn("SSE 线程池已满，拒绝请求: sessionId={}", finalSessionId1);
            try {
                emitter.send(SseEmitter.event().name("error")
                        .data("{\"msg\":\"系统繁忙，请稍后重试\"}", MediaType.APPLICATION_JSON));
            } catch (Exception ignore) {}
            emitter.complete();
        }

        return emitter;
    }

    /**
     * 取消正在执行的请求
     */
    @PostMapping("/cancel")
    public Map<String, Object> cancel(@RequestBody Map<String, String> body) {
        String sessionId = body == null ? null : body.get("sessionId");
        String requestId = body == null ? null : body.get("requestId");

        boolean cancelled = false;
        String by = "";
        if (requestId != null && !requestId.isBlank()) {
            cancelled = agentLoopService.cancelByRequestId(requestId.trim());
            by = "requestId";
        } else if (sessionId != null && !sessionId.isBlank()) {
            cancelled = agentLoopService.cancelBySession(sessionId.trim());
            by = "sessionId";
        }

        Map<String, Object> result = new HashMap<>();
        result.put("success", true);
        result.put("cancelled", cancelled);
        result.put("by", by);
        if (sessionId != null) result.put("sessionId", sessionId);
        return result;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "ok");
    }

    /**
     * 日志用截断，避免超长用户消息把单行日志撑爆。
     */
    private static String abbreviate(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) + "…(共 " + s.length() + " 字符)" : s;
    }

    /**
     * JSON字符串转义，防止SSE返回的JSON语法错误
     */
    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

}