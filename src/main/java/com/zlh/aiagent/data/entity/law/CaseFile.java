package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 案件案卷文件：合同、诉讼文书、证据材料、法院文书等归档。
 * 元数据存 MySQL，文件本体存本地目录（agent.case.file-dir）。
 */
@Data
@Entity
@Table(name = "case_file", indexes = {
        @Index(name = "idx_case_file_case", columnList = "caseId")
})
public class CaseFile {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long caseId;

    /** 上传时的原始文件名，用于下载展示 */
    @Column(nullable = false, length = 300)
    private String originalName;

    /** 落盘文件名：8 位随机前缀 + 原始名，避免同名覆盖 */
    @Column(nullable = false, length = 160)
    private String storedName;

    /** CONTRACT / PLEADING / EVIDENCE / COURT / IDENTITY / AUTHORIZATION / CORRESPONDENCE / OTHER */
    @Column(length = 32)
    private String category;

    @Column(length = 150)
    private String contentType;

    private Long fileSize;

    @Column(length = 64)
    private String uploadedBy;

    @Column(length = 500)
    private String note;

    private LocalDateTime createdAt;
}
