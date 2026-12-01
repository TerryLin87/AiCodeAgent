package com.zlh.aiagent.instances;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;

public interface ICodingAssistant {
    String chat(@MemoryId String sessionId, @dev.langchain4j.service.UserMessage String message);

    // 新增的流式调用（给 doStreamExecute 用）
    TokenStream chatStream(@MemoryId String sessionId, @dev.langchain4j.service.UserMessage String message);
}
