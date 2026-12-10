package com.zlh.aiagent.controller.interceptor;

import com.zlh.aiagent.utils.JwtUtil;
import com.zlh.aiagent.utils.UserContext;
import io.jsonwebtoken.Claims;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public class JwtInterceptor implements HandlerInterceptor {

    @Autowired
    private JwtUtil jwtUtil;

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse resp, Object handler) throws Exception {
        // 浏览器 CORS 预检不带 Authorization，直接放行
        if ("OPTIONS".equalsIgnoreCase(req.getMethod())) {
            return true;
        }
        String auth = req.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            return unauthorized(resp, "未登录");
        }
        try {
            Claims c = jwtUtil.parse(auth.substring(7));
            UserContext.set(Long.parseLong(c.getSubject()),
                    c.get("username", String.class),
                    c.get("role", String.class),
                    c.get("tenantId", String.class));
            return true;
        } catch (Exception e) {
            return unauthorized(resp, "token 无效或已过期");
        }
    }

    private boolean unauthorized(HttpServletResponse resp, String message) throws Exception {
        resp.setStatus(401);
        resp.setContentType("application/json;charset=UTF-8");
        resp.getWriter().write("{\"code\":401,\"message\":\"" + message + "\"}");
        return false;
    }

    @Override
    public void afterCompletion(HttpServletRequest req, HttpServletResponse resp, Object h, Exception e) {
        UserContext.clear();
    }
}
