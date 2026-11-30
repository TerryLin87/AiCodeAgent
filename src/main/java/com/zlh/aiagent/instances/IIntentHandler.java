package com.zlh.aiagent.instances;

import com.zlh.aiagent.data.common.CommonIntentResult;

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
}
