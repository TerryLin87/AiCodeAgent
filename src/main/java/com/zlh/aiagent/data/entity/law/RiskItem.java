package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 合同审查发现的结构化风险项。
 *
 * <p>由 {@code RiskReportParser} 从审查报告的 Markdown 中解析而来，与 {@link ContractInfo}
 * 通过 contractId 关联，供前端渲染"风险清单"并定位合同原文。</p>
 */
@Data
@Entity
@Table(name = "risk_item", indexes = {
        @Index(name = "idx_risk_contract_id", columnList = "contractId"),
        @Index(name = "idx_risk_file_path", columnList = "filePath")
})
public class RiskItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 关联的审查记录 id（ContractInfo.id） */
    private Long contractId;

    /** 被审合同的文件名，方便按文件回看 */
    private String filePath;

    /** 来源：playbook（Playbook 标准偏离）/ compliance（法条合规轮） */
    private String source;

    /** 风险标题 */
    private String title;

    /** 风险等级：HIGH / MEDIUM / LOW */
    private String riskLevel;

    /** 条款类型（可从标题或合同切分推断，允许为空） */
    private String clauseType;

    /** 原合同条款（命中片段，前端据此在合同全文里定位并高亮） */
    @Column(columnDefinition = "TEXT")
    private String originalClause;

    /** 标准要求 */
    @Column(columnDefinition = "TEXT")
    private String standardRequirement;

    /** 法律依据（保留 [ref:xxx] 标记） */
    @Column(columnDefinition = "TEXT")
    private String legalBasis;

    /** 修改建议 */
    @Column(columnDefinition = "TEXT")
    private String suggestion;

    /** 引用的法条 sourceId，逗号分隔，前端据此跳法条详情 */
    @Column(columnDefinition = "TEXT")
    private String refIds;

    /**
     * 命中的规则业务编号（仅 playbook 来源的第一轮有值）。
     *
     * <p>规则驱动审查下，风险条目的数量和顺序由规则库决定：命中哪条规则、
     * 就产出哪个编号的风险项，模型不参与“报几条、报什么”的决策。</p>
     */
    private String ruleKey;

    /**
     * 当次审查使用的规则集版本指纹（合同类型 + 各规则 ruleKey:version:内容 的摘要）。
     * 判据版本化：同指纹下重审可复算，改规则即换指纹，而不是回放旧记录。
     */
    @Column(length = 64)
    private String ruleSetVersion;

    private LocalDateTime createTime;
}
