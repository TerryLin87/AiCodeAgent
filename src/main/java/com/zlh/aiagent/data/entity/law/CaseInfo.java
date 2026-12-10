package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 案件主数据。AI 审出的风险清单、文书、期限最终都挂到案件上。
 */
@Data
@Entity
@Table(name = "case_info", indexes = {
        @Index(name = "idx_case_no", columnList = "caseNo"),
        @Index(name = "idx_case_client", columnList = "clientId"),
        @Index(name = "idx_case_status", columnList = "status"),
        @Index(name = "idx_case_tenant", columnList = "tenantId")
})
public class CaseInfo {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String tenantId;

    /** 所内案号 */
    @Column(length = 64)
    private String caseNo;

    @Column(nullable = false, length = 256)
    private String caseName;

    /** CIVIL / ADMIN / NON_LITIGATION / COUNSEL / ENFORCEMENT / ARBITRATION */
    private String caseType;

    /** 案由 */
    private String cause;

    /** 委托方客户 id */
    private Long clientId;
    /** 委托方名称快照，避免客户改名后历史案件显示错乱 */
    private String clientName;

    private String court;

    private BigDecimal caseAmount;

    private Long leadUserId;
    private String leadUserName;
    private String deptName;

    /** INTAKE / FILING / EVIDENCE / DRAFTING / PRETRIAL / JUDGMENT / ARCHIVED */
    private String stage;

    /** ACTIVE / CLOSED */
    private String status;

    /** PASSED / SOFT_PENDING / HARD / WAIVED */
    private String conflictStatus;

    private LocalDate filingDate;
    private LocalDate closingDate;

    @Column(columnDefinition = "TEXT")
    private String description;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
