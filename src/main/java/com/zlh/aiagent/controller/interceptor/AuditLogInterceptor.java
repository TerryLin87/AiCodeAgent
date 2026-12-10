package com.zlh.aiagent.controller.interceptor;

import com.zlh.aiagent.data.entity.law.AuditLog;
import com.zlh.aiagent.filter.TraceIdFilter;
import com.zlh.aiagent.jpa.law.AuditLogRepository;
import com.zlh.aiagent.utils.TenantContext;
import com.zlh.aiagent.utils.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.time.LocalDateTime;
import java.util.Set;

/**
 * 写操作审计：只记录 /api 下的 POST/PUT/DELETE/PATCH，不落请求体，避免密码等敏感信息入库。
 */
@Slf4j
@Component
public class AuditLogInterceptor implements HandlerInterceptor {

    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "DELETE", "PATCH");
    private static final String ATTR_START = "audit.start";
    private static final String ATTR_USER_ID = "audit.userId";
    private static final String ATTR_USERNAME = "audit.username";
    private static final String ATTR_TENANT = "audit.tenantId";
    private static final String ATTR_TRACE = "audit.traceId";

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse resp, Object handler) {
        String path = req.getRequestURI();
        if (!WRITE_METHODS.contains(req.getMethod().toUpperCase())
                || !path.startsWith("/api/") || path.startsWith("/api/auth/")) {
            return true;
        }
        req.setAttribute(ATTR_START, System.currentTimeMillis());
        req.setAttribute(ATTR_USER_ID, UserContext.getUserId());
        req.setAttribute(ATTR_USERNAME, UserContext.getUsername());
        req.setAttribute(ATTR_TENANT, TenantContext.current());
        req.setAttribute(ATTR_TRACE, MDC.get(TraceIdFilter.TRACE_ID));
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest req, HttpServletResponse resp, Object handler, Exception ex) {
        Object start = req.getAttribute(ATTR_START);
        if (start == null) {
            return;
        }
        try {
            AuditLog logEntry = new AuditLog();
            logEntry.setUserId((Long) req.getAttribute(ATTR_USER_ID));
            logEntry.setUsername((String) req.getAttribute(ATTR_USERNAME));
            logEntry.setTenantId((String) req.getAttribute(ATTR_TENANT));
            logEntry.setMethod(req.getMethod());
            logEntry.setPath(truncate(req.getRequestURI(), 500));
            logEntry.setQuery(truncate(req.getQueryString(), 1000));
            logEntry.setStatus(resp.getStatus());
            logEntry.setIp(truncate(clientIp(req), 64));
            logEntry.setTraceId((String) req.getAttribute(ATTR_TRACE));
            logEntry.setDurationMs(System.currentTimeMillis() - (Long) start);
            logEntry.setCreatedAt(LocalDateTime.now());
            auditLogRepository.save(logEntry);
        } catch (Exception e) {
            log.warn("审计日志落库失败: {} {}", req.getMethod(), req.getRequestURI(), e);
        }
    }

    private static String clientIp(HttpServletRequest req) {
        String forwarded = req.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            return (comma > 0 ? forwarded.substring(0, comma) : forwarded).trim();
        }
        return req.getRemoteAddr();
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
