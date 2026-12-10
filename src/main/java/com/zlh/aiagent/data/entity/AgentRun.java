package com.zlh.aiagent.data.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一轮 Agent 执行的运行记录，用于 KPI、排障与后续评测。
 */
@Data
@Entity
@Table(name = "agent_run", indexes = {
        @Index(name = "idx_agent_run_tenant", columnList = "tenantId"),
        @Index(name = "idx_agent_run_session", columnList = "sessionId"),
        @Index(name = "idx_agent_run_created", columnList = "createdAt")
})
public class AgentRun {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String runId;

    private String sessionId;

    private String userId;

    private String tenantId;

    private String domain;

    /** mcp / subagent:xxx / intent:xxx */
    private String route;

    @Column(columnDefinition = "TEXT")
    private String question;

    private Integer toolCalls;

    private Long durationMs;

    /** OK / ERROR / CANCELLED / BUDGET */
    private String status;

    private Boolean budgetExhausted;

    @Column(columnDefinition = "TEXT")
    private String errorMessage;

    private String traceId;

    private LocalDateTime createdAt;
}
