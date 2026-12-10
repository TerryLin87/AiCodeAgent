package com.zlh.aiagent.utils;

public class UserContext {
    private static final ThreadLocal<Long> USER_ID = new ThreadLocal<>();
    private static final ThreadLocal<String> USERNAME = new ThreadLocal<>();
    private static final ThreadLocal<String> ROLE = new ThreadLocal<>();
    private static final ThreadLocal<String> TENANT = new ThreadLocal<>();

    public static void set(Long id, String username, String role, String tenant) {
        USER_ID.set(id);
        USERNAME.set(username);
        ROLE.set(role);
        TENANT.set(tenant);
    }

    public static Long getUserId() { return USER_ID.get(); }
    public static String getUsername() { return USERNAME.get(); }
    public static String getRole() { return ROLE.get(); }
    public static String getTenantId() { return TENANT.get(); }

    public static void clear() {
        USER_ID.remove();
        USERNAME.remove();
        ROLE.remove();
        TENANT.remove();
    }
}
