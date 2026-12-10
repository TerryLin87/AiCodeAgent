package com.zlh.aiagent.controller;

import com.zlh.aiagent.data.entity.law.User;
import com.zlh.aiagent.jpa.law.UserRepository;
import com.zlh.aiagent.utils.JwtUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;


@Slf4j
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtUtil jwtUtil;

    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody Map<String, String> body) {
        String username = body.get("username");
        String password = body.get("password");
        if (username == null || password == null) {
            return Map.of("success", false, "message", "用户名或密码为空");
        }
        Optional<User> opt = userRepository.findByUsername(username);
        if (opt.isEmpty() || !encoder.matches(password, opt.get().getPassword())) {
            log.warn("[登录失败] username={}", username);
            return Map.of("success", false, "message", "用户名或密码错误");
        }
        User u = opt.get();
        String token = jwtUtil.generate(u.getId(), u.getUsername(), u.getRole(), u.getTenantId());
        log.info("[登录成功] username={}, role={}, tenant={}", u.getUsername(), u.getRole(), u.getTenantId());
        return Map.of("success", true, "token", token,
                "userId", u.getId(), "username", u.getUsername(),
                "displayName", u.getDisplayName() == null ? u.getUsername() : u.getDisplayName(),
                "role", u.getRole(), "tenantId", u.getTenantId());
    }

    /** 初始化默认管理员（仅当表为空时执行，生产环境请改成配置或手动插入） */
    @PostMapping("/init-admin")
    public Map<String, Object> initAdmin() {
        if (userRepository.count() > 0) {
            return Map.of("success", true, "message", "用户已存在，跳过");
        }
        User u = new User();
        u.setUsername("admin");
        u.setPassword(encoder.encode("admin123"));
        u.setDisplayName("管理员");
        u.setRole("ADMIN");
        u.setTenantId("default");
        u.setCreatedAt(LocalDateTime.now());
        userRepository.save(u);
        return Map.of("success", true, "message", "默认管理员已创建：admin / admin123");
    }
}