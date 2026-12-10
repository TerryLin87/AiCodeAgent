package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 管理审计：记录登录用户对业务数据的写操作，满足律所追溯要求。
 */
@Data
@Entity
@Table(name = "audit_log", indexes = {
        @Index(name = "idx_audit_tenant_time", columnList = "tenantId,createdAt")
})
public class AuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(length = 64)
    private String tenantId;

    private Long userId;

    @Column(length = 64)
    private String username;

    @Column(length = 10)
    private String method;

    @Column(length = 500)
    private String path;

    @Column(length = 1000)
    private String query;

    private Integer status;

    @Column(length = 64)
    private String ip;

    @Column(length = 64)
    private String traceId;

    private Long durationMs;

    private LocalDateTime createdAt;
}
