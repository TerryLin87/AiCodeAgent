package com.zlh.aiagent.controller.interceptor;

import com.zlh.aiagent.utils.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Set;

/**
 * 最小 RBAC：模板配置与系统管理只允许 ADMIN，其余业务接口对已登录用户开放。
 * 进一步的数据范围控制由租户隔离负责。
 */
@Component
public class RoleInterceptor implements HandlerInterceptor {

    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "DELETE", "PATCH");

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse resp, Object handler) throws Exception {
        if ("ADMIN".equalsIgnoreCase(UserContext.getRole())) {
            return true;
        }
        String path = req.getRequestURI();
        boolean adminArea = path.startsWith("/api/admin");
        boolean adminWrite = WRITE_METHODS.contains(req.getMethod().toUpperCase())
                && (path.startsWith("/api/playbook")
                || path.startsWith("/api/contract/review-profiles"));
        if (!adminArea && !adminWrite) {
            return true;
        }
        resp.setStatus(403);
        resp.setContentType("application/json;charset=UTF-8");
        resp.getWriter().write("{\"code\":403,\"message\":\"需要管理员权限\"}");
        return false;
    }
}
