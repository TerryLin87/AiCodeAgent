package com.zlh.aiagent.config;

import com.zlh.aiagent.controller.interceptor.AuditLogInterceptor;
import com.zlh.aiagent.controller.interceptor.DebugLocalOnlyInterceptor;
import com.zlh.aiagent.controller.interceptor.JwtInterceptor;
import com.zlh.aiagent.controller.interceptor.RoleInterceptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    @Autowired
    private DebugLocalOnlyInterceptor debugLocalOnlyInterceptor;

    @Autowired
    private JwtInterceptor jwtInterceptor;

    @Autowired
    private RoleInterceptor roleInterceptor;

    @Autowired
    private AuditLogInterceptor auditLogInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(debugLocalOnlyInterceptor).addPathPatterns("/debug/**");
        registry.addInterceptor(jwtInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/auth/**");
        // 审计先于 RBAC：被 403 拒绝的写请求同样要留痕
        registry.addInterceptor(auditLogInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/auth/**");
        registry.addInterceptor(roleInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/auth/**");
    }
}
