package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 案件当事人：委托方 / 对方 / 关联方。同一主体在不同案件中角色可以不同。
 */
@Data
@Entity
@Table(name = "case_party", indexes = {
        @Index(name = "idx_case_party_case", columnList = "caseId"),
        @Index(name = "idx_case_party_norm", columnList = "normalizedName"),
        @Index(name = "idx_case_party_client", columnList = "clientId")
})
public class CaseParty {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long caseId;

    /** 关联客户档案（委托方通常有值，对方/关联方可为空） */
    private Long clientId;

    @Column(nullable = false, length = 256)
    private String partyName;

    /** 规范化名称，用于冲突检索 */
    @Column(nullable = false, length = 256)
    private String normalizedName;

    /** CLIENT / OPPOSING / RELATED */
    private String role;

    /** ENTERPRISE / INDIVIDUAL / GOVERNMENT / OTHER */
    private String partyType;

    private String creditCode;
    private String legalRepresentative;
    private String idNumber;
    private String contactPhone;

    @Column(columnDefinition = "TEXT")
    private String remark;

    private LocalDateTime createdAt;
}
