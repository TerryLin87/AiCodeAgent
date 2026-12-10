package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 律所知识库文档：原始文件存 agentmcp，元数据入库，正文分块向量化到 Milvus。
 */
@Data
@Entity
@Table(name = "knowledge_doc", indexes = {
        @Index(name = "idx_knowledge_tenant", columnList = "tenantId"),
        @Index(name = "idx_knowledge_category", columnList = "category")
})
public class KnowledgeDoc {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String tenantId;

    @Column(nullable = false, length = 256)
    private String title;

    /** CONTRACT_TEMPLATE / PRACTICE_NOTE / POLICY / LAW_COMPILATION / OTHER */
    private String category;

    private String originalFileName;

    /** agentmcp 落盘文件名（I:/law_contracts 下的相对名） */
    private String storedName;

    private String contentType;

    private Long fileSize;

    /** PROCESSING / READY / FAILED */
    private String status;

    private Integer chunkCount;

    @Column(columnDefinition = "TEXT")
    private String errorMessage;

    private String createdBy;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
