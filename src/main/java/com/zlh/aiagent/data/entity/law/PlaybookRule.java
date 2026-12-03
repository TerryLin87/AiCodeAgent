package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

@Data
@Entity
@Table(name = "playbook_rule")
public class PlaybookRule {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String contractType; // 如：采购合同

    @Column(nullable = false)
    private String clauseType;   // 如：违约责任、验收条款

    @Column(columnDefinition = "TEXT", nullable = false)
    private String standardText; // 标准条款要求

    @Column(columnDefinition = "TEXT")
    private String riskWarning;  // 风险提示

    private String riskLevel;    // HIGH / MEDIUM / LOW

    /**
     * 稳定业务编号：规则在库中的语义标识，默认取 contractType + ":" + clauseType。
     *
     * <p>审查时以该编号逐条回填风险项，保证“同一条规则 → 同一个风险点条目”，
     * 不随数据库自增 id 或规则重建而漂移；也为跨版本比对提供锚点。</p>
     */
    @Column(length = 256)
    private String ruleKey;

    /**
     * 规则版本：规则内容每次变更时 +1。用于判据版本化——
     * 审查结果会记录当次使用的规则集指纹，便于复盘“用哪一版规则审的”。
     */
    private Integer version;
}