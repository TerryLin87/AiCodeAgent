package com.zlh.aiagent.service.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zlh.aiagent.config.HitlProperties;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * 工具执行前的人工确认闸门。
 *
 * <p>交互式 SSE 会话通过 {@link #registerChannel} 注册确认通道；工具线程调用
 * {@link #confirmIfNeeded} 阻塞等待，前端通过 /api/chat/confirm 完成决议。
 * 没有活跃通道的链路（如异步审查）按 allowWhenNoChannel 处理，不改变既有行为。</p>
 */
@Slf4j
@Service
public class HitlConfirmationService {

    public static final String DENIED_MESSAGE =
            "[HITL_DENIED] 用户拒绝执行该工具。请不要重试，基于已获取的信息继续回答。";
    public static final String TIMEOUT_MESSAGE =
            "[HITL_TIMEOUT] 等待用户确认超时，工具未执行。请提示用户重新发起或缩小范围。";
    public static final String UNAVAILABLE_MESSAGE =
            "[HITL_UNAVAILABLE] 当前链路无法完成人工确认，工具未执行。";

    private final HitlProperties properties;
    private final ObjectMapper objectMapper;
    private final Map<String, Channel> channels = new ConcurrentHashMap<>();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    public HitlConfirmationService(HitlProperties properties,
                                   @Qualifier("agentSessionObjectMapper") ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    private record Channel(Long userId, String tenantId, Consumer<String> sink) {
    }

    private record Pending(String sessionId, Long userId, String tenantId,
                           CompletableFuture<Boolean> future) {
    }

    public void registerChannel(String sessionId, Long userId, String tenantId, Consumer<String> sink) {
        if (sessionId == null || sink == null) {
            return;
        }
        Channel previous = channels.put(sessionId, new Channel(userId, tenantId, sink));
        if (previous != null) {
            cancelPending(sessionId, "通道被新的对话流替换");
        }
        log.debug("HITL 通道已注册: session={}, user={}", sessionId, userId);
    }

    public void unregisterChannel(String sessionId) {
        if (sessionId == null) {
            return;
        }
        channels.remove(sessionId);
        cancelPending(sessionId, "确认通道已关闭");
        log.debug("HITL 通道已注销: session={}", sessionId);
    }

    /**
     * @return null 表示允许继续执行；非 null 为拦截提示，直接作为工具结果返回给模型。
     */
    public String confirmIfNeeded(String sessionId, String toolName, String arguments) {
        if (!properties.isEnabled() || toolName == null
                || !properties.getTools().contains(toolName)) {
            return null;
        }
        Channel channel = sessionId == null ? null : channels.get(sessionId);
        if (channel == null) {
            return properties.isAllowWhenNoChannel() ? null : UNAVAILABLE_MESSAGE;
        }

        String confirmationId = "hitl-" + UUID.randomUUID();
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        pending.put(confirmationId, new Pending(sessionId, channel.userId(), channel.tenantId(), future));

        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("confirmationId", confirmationId);
            payload.put("toolName", toolName);
            payload.put("arguments", abbreviate(arguments, 500));
            payload.put("timeoutSeconds", properties.getTimeoutSeconds());
            channel.sink().accept(objectMapper.writeValueAsString(payload));
            log.info("HITL 等待确认: session={}, tool={}, id={}", sessionId, toolName, confirmationId);
        } catch (Exception e) {
            pending.remove(confirmationId);
            log.warn("HITL 确认事件发送失败: session={}, tool={}, reason={}",
                    sessionId, toolName, e.getMessage());
            return UNAVAILABLE_MESSAGE;
        }

        try {
            boolean approved = Boolean.TRUE.equals(
                    future.get(Math.max(5, properties.getTimeoutSeconds()), TimeUnit.SECONDS));
            log.info("HITL 确认结果: session={}, tool={}, approved={}", sessionId, toolName, approved);
            return approved ? null : DENIED_MESSAGE;
        } catch (TimeoutException e) {
            log.warn("HITL 确认超时: session={}, tool={}", sessionId, toolName);
            return TIMEOUT_MESSAGE;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return UNAVAILABLE_MESSAGE;
        } catch (ExecutionException e) {
            log.warn("HITL 确认异常: session={}, tool={}, reason={}",
                    sessionId, toolName, e.getMessage());
            return UNAVAILABLE_MESSAGE;
        } finally {
            pending.remove(confirmationId);
        }
    }

    /**
     * 前端提交确认结果。只允许发起会话的同一用户/租户操作，避免跨会话代批。
     */
    public boolean resolve(String confirmationId, boolean approved, Long userId, String tenantId) {
        if (confirmationId == null) {
            return false;
        }
        Pending item = pending.get(confirmationId);
        if (item == null) {
            return false;
        }
        if (!Objects.equals(item.userId(), userId) || !Objects.equals(item.tenantId(), tenantId)) {
            log.warn("HITL 确认归属不匹配: id={}, expectedUser={}, actualUser={}",
                    confirmationId, item.userId(), userId);
            return false;
        }
        return item.future().complete(approved);
    }

    private void cancelPending(String sessionId, String reason) {
        pending.forEach((id, item) -> {
            if (Objects.equals(sessionId, item.sessionId())) {
                item.future().complete(false);
                pending.remove(id);
                log.info("HITL 待确认已取消: id={}, reason={}", id, reason);
            }
        });
    }

    private static String abbreviate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }

    @PreDestroy
    public void shutdown() {
        pending.forEach((id, item) -> item.future().complete(false));
        pending.clear();
        channels.clear();
    }
}
