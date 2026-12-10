package com.zlh.aiagent.service.common.response;

/**
 * 领域回答后处理实现：由 Router 按 {@code agent.domain.name} 选择。
 */
public interface DomainResponsePostProcessor extends ResponsePostProcessor {

    /** 与 DomainConfig.name 对应，如 law / code。 */
    String domain();
}
