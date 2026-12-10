package com.zlh.aiagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 工具人工确认（HITL）：命中 tools 清单的工具在交互式对话中需用户确认后才执行。
 *
 * <p>异步审查等没有前端确认通道的链路会走 allowWhenNoChannel，保持原行为。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "agent.hitl")
public class HitlProperties {

    private boolean enabled = false;

    /** 等待用户确认的最长时间（秒），超时按拒绝处理。 */
    private long timeoutSeconds = 120;

    /** 没有活跃确认通道（如异步审查）时是否直接放行。 */
    private boolean allowWhenNoChannel = true;

    private Set<String> tools = new LinkedHashSet<>();
}
