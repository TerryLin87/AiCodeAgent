package com.zlh.aiagent.service.common.response;

import com.zlh.aiagent.config.DomainConfig;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按当前领域选择后处理实现；没有领域实现时回落到默认实现。
 */
@Primary
@Service
public class ResponsePostProcessorRouter implements ResponsePostProcessor {

    private final DomainConfig domainConfig;
    private final DefaultResponsePostProcessor fallback;
    private final Map<String, DomainResponsePostProcessor> byDomain = new LinkedHashMap<>();

    public ResponsePostProcessorRouter(DomainConfig domainConfig,
                                       DefaultResponsePostProcessor fallback,
                                       List<DomainResponsePostProcessor> processors) {
        this.domainConfig = domainConfig;
        this.fallback = fallback;
        if (processors != null) {
            for (DomainResponsePostProcessor p : processors) {
                if (p.domain() != null) {
                    byDomain.putIfAbsent(p.domain().toLowerCase(), p);
                }
            }
        }
    }

    @Override
    public Processed process(String sessionId, String rawContent) {
        String domain = domainConfig == null || domainConfig.getName() == null
                ? "" : domainConfig.getName().toLowerCase();
        DomainResponsePostProcessor selected = byDomain.get(domain);
        return (selected != null ? selected : fallback).process(sessionId, rawContent);
    }
}
