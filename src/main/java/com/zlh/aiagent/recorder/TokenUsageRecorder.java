package com.zlh.aiagent.recorder;

import com.zlh.aiagent.enums.CallType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Token 用量记录器。
 *
 * <p>指标维度默认只留 model / call_type / type（低基数，序列数可控）；
 * sessionId 是典型高基数标签（每个会话一组时间序列），默认不进指标，
 * 而是落在 INFO 日志里供按会话检索/账单核对。单机小规模部署确需按会话看用量时，
 * 把 agent.metrics.session-tag 置 true 恢复旧行为。</p>
 */
@Slf4j
@Component
public class TokenUsageRecorder {
    private final MeterRegistry meterRegistry;
    private final Map<String, Counter> counterCache = new ConcurrentHashMap<>();

    /** 是否把 sessionId 作为指标标签（默认 false，防 Prometheus 高基数爆炸）。 */
    @Value("${agent.metrics.session-tag:false}")
    private boolean sessionTagEnabled;

    public TokenUsageRecorder(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public void record(String sessionId, String modelName, CallType callType,
                       int inputTokens, int outputTokens) {
        String safeSession = sessionId != null ? sessionId : "unknown";
        // key 不含 session 时 counterCache 天然有界（仅模型档位 × 调用类型组合）
        String key = (sessionTagEnabled ? safeSession + "|" : "")
                + modelName + "|" + callType.name();

        Counter inputCounter = counterCache.computeIfAbsent(key + "|input",
                k -> buildCounter(modelName, callType, safeSession, "input"));
        Counter outputCounter = counterCache.computeIfAbsent(key + "|output",
                k -> buildCounter(modelName, callType, safeSession, "output"));

        inputCounter.increment(inputTokens);
        outputCounter.increment(outputTokens);

        // 会话维度的用量口径靠日志保留（指标已降基数），INFO 级别便于成本核算与对账
        log.info("Token usage: session={}, model={}, callType={}, input={}, output={}",
                safeSession, modelName, callType, inputTokens, outputTokens);
    }

    private Counter buildCounter(String modelName, CallType callType, String safeSession, String type) {
        Counter.Builder builder = Counter.builder("agent_llm_token_total")
                .tag("model", modelName)
                .tag("call_type", callType.name())
                .tag("type", type);
        if (sessionTagEnabled) {
            builder.tag("session", safeSession);
        }
        return builder.register(meterRegistry);
    }
}
