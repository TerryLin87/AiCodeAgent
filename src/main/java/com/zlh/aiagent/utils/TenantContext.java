package com.zlh.aiagent.utils;

/**
 * 当前请求的租户。登录用户由 JWT 注入；异步任务/单测等无请求上下文时回落到 default。
 */
public final class TenantContext {

    public static final String DEFAULT_TENANT = "default";

    private TenantContext() {
    }

    public static String current() {
        String tenant = UserContext.getTenantId();
        return tenant == null || tenant.isBlank() ? DEFAULT_TENANT : tenant.trim();
    }
}
