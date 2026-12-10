package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 异步合同审查任务：HTTP 请求只负责创建任务，审查在后台线程执行，
 * 前端轮询状态与进度，避免 200 秒级 SSE 长连接在生产环境被网关/代理掐断。
 */
@Data
@Entity
@Table(name = "review_task", indexes = {
        @Index(name = "idx_review_task_tenant", columnList = "tenantId"),
        @Index(name = "idx_review_task_file", columnList = "filePath")
})
public class ReviewTask {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String tenantId;

    private String filePath;

    private Long profileId;

    private Long caseId;

    /** QUEUED / RUNNING / DONE / FAILED */
    private String status;

    /** 最近一条进度文案 */
    private String progress;

    @Column(columnDefinition = "TEXT")
    private String errorMessage;

    private Long contractId;

    private String reportFileName;

    private Integer promptTokens;

    private Integer completionTokens;

    private Integer riskCount;

    private String createdBy;

    /** 与后端追溯日志对应，便于按 traceId 排查 */
    private String traceId;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
