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
        @Index(name = "idx_risk_file_path", columnList = "filePath"),
        @Index(name = "idx_risk_tenant", columnList = "tenantId")
})
public class RiskItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 所属租户，随合同审查记录写入，用于收件箱与质量统计隔离 */
    private String tenantId;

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

    /** 复核状态：待复核（新检出默认值）。 */
    public static final String STATUS_PENDING = "PENDING";
    /** 复核状态：已采纳（律师认可该风险，要求按建议修改）。 */
    public static final String STATUS_ACCEPTED = "ACCEPTED";
    /** 复核状态：已忽略（律师判定为误报或业务上可接受）。 */
    public static final String STATUS_IGNORED = "IGNORED";

    /**
     * 复核状态：PENDING / ACCEPTED / IGNORED。
     *
     * <p>历史数据可能为 null，读取时一律按 PENDING 处理。</p>
     */
    @Column(length = 16)
    private String reviewStatus;

    /** 复核人（律师姓名或工号，由前端传入）。 */
    private String reviewer;

    /** 复核意见：采纳理由、忽略原因等。 */
    @Column(columnDefinition = "TEXT")
    private String reviewComment;

    /**
     * 是否被复核人标记为 AI 误报。
     *
     * <p>仅 IGNORED 时有意义：true=误报，false/null=风险存在但业务上可接受。
     * 质量统计据此区分“误报率”和“业务豁免”。</p>
     */
    private Boolean falsePositive;

    /** 复核时间（状态回到 PENDING 时清空）。 */
    private LocalDateTime reviewTime;

    private LocalDateTime createTime;
}
