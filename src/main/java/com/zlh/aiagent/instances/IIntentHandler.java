package com.zlh.aiagent.instances;

import com.zlh.aiagent.data.common.CommonIntentResult;
import com.zlh.aiagent.instances.subagent.ISubAgent;

import java.util.Map;

public interface IIntentHandler {
    /** Handler 名称，用于日志 */
    String getName();

    /**
     * 是否命中当前意图。
     */
    boolean matches(String message);

    /**
     * 处理意图，返回结果。返回 null 表示“我不处理，交给下一个 Handler”。
     */
    CommonIntentResult handle(String sessionId, String message, Map<String, Object> context);

    /**
     * 流式场景下，若本意图由某个子 Agent 承接，则返回该子 Agent，
     * 由外层直接对其做真流式执行（逐 token 下发），不再走同步 handle 的逐字回放。
     *
     * <p>返回 null 表示沿用 {@link #handle} 的同步结果。</p>
     */
    default ISubAgent getStreamSubAgent(String message) {
        return null;
    }
}
