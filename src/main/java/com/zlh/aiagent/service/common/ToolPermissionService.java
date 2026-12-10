package com.zlh.aiagent.service.common;

import com.zlh.aiagent.config.ToolSecurityProperties;
import com.zlh.aiagent.utils.UserContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 工具级角色权限校验。
 */
@Slf4j
@Service
public class ToolPermissionService {

    private final ToolSecurityProperties properties;

    public ToolPermissionService(ToolSecurityProperties properties) {
        this.properties = properties;
    }

    /**
     * @return null 表示允许；否则返回给模型/用户的拒绝提示
     */
    public String denyReason(String toolName) {
        ToolSecurityProperties.Rbac rbac = properties.getRbac();
        if (rbac == null || !rbac.isEnabled() || toolName == null) {
            return null;
        }
        String role = UserContext.getRole();
        if (role == null || role.isBlank()) {
            return null;
        }
        List<String> allowed = rbac.getPermissions().get(role);
        if (allowed == null) {
            // 未配置的角色保持旧行为，避免升级后误伤
            return null;
        }
        if (allowed.contains("*") || allowed.contains(toolName)) {
            return null;
        }
        log.warn("角色 {} 无权调用工具 {}，已拦截", role, toolName);
        return "[权限不足] 当前角色无权调用工具 " + toolName + "。";
    }
}
