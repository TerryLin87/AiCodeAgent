package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * AI 辅助生成的律所文书：案件上下文 + 模板 → 大模型起草 → 律师编辑后导出 Word。
 */
@Data
@Entity
@Table(name = "draft_doc", indexes = {
        @Index(name = "idx_draft_tenant", columnList = "tenantId"),
        @Index(name = "idx_draft_case", columnList = "caseId")
})
public class DraftDoc {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String tenantId;

    private Long caseId;

    /** 立案时的案件名称快照，案件改名不影响历史文书 */
    private String caseName;

    /** CIVIL_COMPLAINT / DEFENSE_STATEMENT / LAWYER_LETTER / LEGAL_OPINION */
    private String templateType;

    @Column(nullable = false, length = 256)
    private String title;

    @Column(columnDefinition = "TEXT")
    private String content;

    /** DRAFT */
    private String status;

    /** 最近一次导出的 Word 文件名（agentmcp 落盘） */
    private String fileName;

    private String createdBy;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
