package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 合同要素：金额、期限、付款节点、违约金、管辖、生效/终止等，带原文片段与位置。
 */
@Data
@Entity
@Table(name = "contract_element", indexes = {
        @Index(name = "idx_element_contract", columnList = "contractId")
})
public class ContractElement {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long contractId;
    private String filePath;

    /** PARTY_A / PARTY_B / AMOUNT / TERM / PAYMENT_NODE / PENALTY / JURISDICTION / EFFECTIVE_DATE / TERMINATION / OTHER */
    private String elementType;

    private String label;

    @Column(columnDefinition = "TEXT")
    private String value;

    /** 原文命中的完整句子/条款片段，供前端定位 */
    @Column(columnDefinition = "TEXT")
    private String sourceText;

    private Integer charStart;
    private Integer charEnd;

    private Double confidence;

    /** LLM / RULE */
    private String extractor;

    private LocalDateTime createdAt;
}
