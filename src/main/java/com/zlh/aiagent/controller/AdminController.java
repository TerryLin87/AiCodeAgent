package com.zlh.aiagent.controller;

import com.zlh.aiagent.data.entity.law.AuditLog;
import com.zlh.aiagent.data.entity.law.User;
import com.zlh.aiagent.jpa.law.AuditLogRepository;
import com.zlh.aiagent.jpa.law.UserRepository;
import com.zlh.aiagent.utils.TenantContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 系统管理：租户内账号维护与审计查询。仅 ADMIN 可访问（RoleInterceptor）。
 */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private static final Set<String> ROLES = Set.of("ADMIN", "LAWYER");

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AuditLogRepository auditLogRepository;

    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    @GetMapping("/users")
    public Map<String, Object> users(@RequestParam(defaultValue = "1") int page,
                                     @RequestParam(defaultValue = "20") int size) {
        String tenant = TenantContext.current();
        int safePage = Math.max(0, page - 1);
        int safeSize = Math.min(Math.max(1, size), 100);
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.ASC, "id"));
        Page<User> p = userRepository.findByTenantId(tenant, pageable);

        List<Map<String, Object>> list = p.getContent().stream().map(u -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", u.getId());
            item.put("username", u.getUsername());
            item.put("displayName", u.getDisplayName());
            item.put("role", u.getRole());
            item.put("tenantId", u.getTenantId());
            item.put("createdAt", u.getCreatedAt());
            return item;
        }).collect(Collectors.toList());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", p.getTotalElements());
        result.put("page", page);
        result.put("size", safeSize);
        result.put("list", list);
        return result;
    }

    @PostMapping("/users")
    public Map<String, Object> createUser(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> req = body == null ? Map.of() : body;
        String username = text(req.get("username"));
        String password = text(req.get("password"));
        String displayName = text(req.get("displayName"));
        String role = text(req.get("role"));
        if (username == null || username.isBlank()) {
            return fail("用户名不能为空");
        }
        username = username.trim();
        if (username.length() < 2 || username.length() > 64) {
            return fail("用户名长度应为 2-64");
        }
        if (password == null || password.length() < 6) {
            return fail("密码至少 6 位");
        }
        String normalizedRole = role == null ? "LAWYER" : role.trim().toUpperCase(Locale.ROOT);
        if (!ROLES.contains(normalizedRole)) {
            return fail("角色仅支持 ADMIN / LAWYER");
        }
        if (userRepository.existsByUsername(username)) {
            return fail("用户名已存在");
        }
        User user = new User();
        user.setUsername(username);
        user.setPassword(encoder.encode(password));
        user.setDisplayName(displayName == null || displayName.isBlank() ? username : displayName.trim());
        user.setRole(normalizedRole);
        // 管理员只能在本租户内建号，防止越权创建其他租户账号
        user.setTenantId(TenantContext.current());
        user.setCreatedAt(LocalDateTime.now());
        User saved = userRepository.save(user);
        return Map.of("success", true, "id", saved.getId());
    }

    @PutMapping("/users/{id}/password")
    public Map<String, Object> resetPassword(@PathVariable Long id,
                                              @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> req = body == null ? Map.of() : body;
        String password = text(req.get("password"));
        if (password == null || password.length() < 6) {
            return fail("密码至少 6 位");
        }
        User user = userRepository.findByIdAndTenantId(id, TenantContext.current()).orElse(null);
        if (user == null) {
            return fail("用户不存在");
        }
        userRepository.updatePassword(id, encoder.encode(password));
        return Map.of("success", true);
    }

    @GetMapping("/audit")
    public Map<String, Object> audit(@RequestParam(defaultValue = "1") int page,
                                     @RequestParam(defaultValue = "20") int size) {
        int safePage = Math.max(0, page - 1);
        int safeSize = Math.min(Math.max(1, size), 100);
        Page<AuditLog> p = auditLogRepository.findByTenantIdOrderByIdDesc(
                TenantContext.current(), PageRequest.of(safePage, safeSize));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", p.getTotalElements());
        result.put("page", page);
        result.put("size", safeSize);
        result.put("list", p.getContent());
        return result;
    }

    private static Map<String, Object> fail(String message) {
        return Map.of("success", false, "message", message);
    }

    private static String text(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
