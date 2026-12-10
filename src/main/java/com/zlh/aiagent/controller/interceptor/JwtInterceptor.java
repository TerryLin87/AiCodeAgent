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
//        String auth = req.getHeader("Authorization");
//        if (auth == null || !auth.startsWith("Bearer ")) {
//            resp.setStatus(401);
//            resp.setContentType("application/json;charset=UTF-8");
//            resp.getWriter().write("{\"code\":401,\"message\":\"未登录\"}");
//            return false;
//        }
//        try {
//            Claims c = jwtUtil.parse(auth.substring(7));
//            UserContext.set(Long.parseLong(c.getSubject()),
//                    c.get("username", String.class),
//                    c.get("tenantId", String.class));
//            return true;
//        } catch (Exception e) {
//            resp.setStatus(401);
//            resp.setContentType("application/json;charset=UTF-8");
//            resp.getWriter().write("{\"code\":401,\"message\":\"token 无效或已过期\"}");
//            return false;
//        }

        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest req, HttpServletResponse resp, Object h, Exception e) {
        UserContext.clear();
    }
}