package com.zlh.aiagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具治理配置：角色权限与超时覆盖。
 *
 * <pre>
 * agent:
 *   tool:
 *     timeouts:
 *       findRelatedLaws: 20
 *     rbac:
 *       enabled: true
 *       permissions:
 *         ADMIN: ["*"]
 *         LAWYER: ["findRelatedLaws", "searchFirmKnowledge", "draftLegalDocument", ...]
 * </pre>
 *
 * <p>permissions 未列出的角色默认放行（兼容旧行为）；列出后只允许清单内工具。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "agent.tool")
public class ToolSecurityProperties {

    private Map<String, Long> timeouts = new LinkedHashMap<>();

    /** MCP 工具默认超时（秒），可被 timeouts 按工具名覆盖。 */
    private long mcpTimeoutSeconds = 60;

    private Rbac rbac = new Rbac();

    @Data
    public static class Rbac {
        private boolean enabled = false;
        private Map<String, List<String>> permissions = new LinkedHashMap<>();
    }
}
