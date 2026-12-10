package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 案件证据清单条目。只存清单元数据，证据材料扫描件归入案卷文件。
 */
@Data
@Entity
@Table(name = "case_evidence", indexes = {
        @Index(name = "idx_case_evidence_case", columnList = "caseId")
})
public class CaseEvidence {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long caseId;

    /** 举证序号，同一案件内递增 */
    private Integer seqNo;

    @Column(nullable = false, length = 200)
    private String name;

    /** DOCUMENT / PHYSICAL / WITNESS / AUDIO_VIDEO / ELECTRONIC / APPRAISAL / INSPECTION / PARTY_STATEMENT / OTHER */
    @Column(length = 32)
    private String evidenceType;

    @Column(columnDefinition = "TEXT")
    private String provingPurpose;

    @Column(length = 200)
    private String source;

    private Integer pages;

    private Integer copies;

    /** ORIGINAL（原件）/ COPY（复印件） */
    @Column(length = 16)
    private String originalFlag;

    /** 是否已提交法院 */
    private Boolean submitted;

    @Column(length = 500)
    private String note;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
