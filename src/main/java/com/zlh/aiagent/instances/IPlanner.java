package com.zlh.aiagent.instances;

import com.zlh.aiagent.utils.CancellationToken;
import dev.langchain4j.data.message.AiMessage;

/**
 * 任务规划 SPI：通用主循环只依赖它，不依赖具体领域的 Planner 实现。
 *
 * <p>返回的 {@link AiMessage} 的 toolExecutionRequests 即计划步骤；空计划表示按普通任务处理。</p>
 */
public interface IPlanner {

    AiMessage plan(String task, CancellationToken cancelToken);
}
