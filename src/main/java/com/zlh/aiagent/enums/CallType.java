package com.zlh.aiagent.enums;

import lombok.Getter;

/**
 * LLM 调用类型，用于区分不同场景的超时和 max_tokens。
 */
@Getter
public enum CallType {
    ROUTING(3, 512),
    SUMMARY(10, 1024),
    // 评估模型可能先输出较长推理，2k token 容易在 JSON 前被截断
    EVALUATION(25, 4096),
    MAIN_CHAT(60, 16384),
    // 合同审查：长上下文 + 必须可复现（温度 0），单独一档，不与聊天共用 MAIN_CHAT
    CONTRACT_REVIEW(180, 16384),
    TOOL_CALL(30, 4096),
    PLAN(45, 4096);

    private final int timeoutSeconds;
    private final int maxTokens;

    CallType(int timeoutSeconds, int maxTokens) {
        this.timeoutSeconds = timeoutSeconds;
        this.maxTokens = maxTokens;
    }

}