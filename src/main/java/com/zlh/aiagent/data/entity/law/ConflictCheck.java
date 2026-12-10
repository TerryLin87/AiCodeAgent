package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 利益冲突检索记录：保留每次检索的命中明细与豁免审批，满足律所留痕要求。
 */
@Data
@Entity
@Table(name = "conflict_check", indexes = {
        @Index(name = "idx_conflict_case", columnList = "caseId"),
        @Index(name = "idx_conflict_time", columnList = "checkedAt")
})
public class ConflictCheck {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 立案前检索时为空，立案后回查/复核时有值 */
    private Long caseId;

    @Column(columnDefinition = "TEXT")
    private String queryNames;

    /** PASSED / SOFT / HARD */
    private String status;

    /** 完整命中明细 JSON，便于前端还原与审计 */
    @Column(columnDefinition = "TEXT")
    private String resultJson;

    private String checkedBy;
    private LocalDateTime checkedAt;

    /** NONE / PENDING / APPROVED / REJECTED */
    private String waiverStatus;
    @Column(columnDefinition = "TEXT")
    private String waiverReason;
    private String waiverApprover;
    private LocalDateTime waiverTime;
}
