package com.zlh.aiagent.service.common.response;

import com.zlh.aiagent.data.common.Citation;

import java.util.List;

/**
 * 回答后处理 SPI：同步、SSE、/citations 三条路径统一调用。
 *
 * <p>通用链路只依赖本接口；领域实现（如法务的法名清洗）通过
 * {@link DomainResponsePostProcessor} 挂到对应 domain。</p>
 */
public interface ResponsePostProcessor {

    record Processed(String content, List<Citation> citations, boolean corrected) {
    }

    Processed process(String sessionId, String rawContent);
}
