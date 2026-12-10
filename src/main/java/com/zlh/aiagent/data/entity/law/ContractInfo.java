package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "contract_info", indexes = {
        @Index(name = "idx_contract_tenant", columnList = "tenantId")
})
public class ContractInfo {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 所属租户；历史数据由启动脚本回填为 default */
    private String tenantId;

    private String filePath;       // 文件路径或文件名
    private String partyA;         // 甲方
    private String partyB;         // 乙方
    private BigDecimal contractAmount; // 合同金额
    private String penaltyRate;    // 违约金比例
    private String jurisdiction;   // 管辖约定
    private String effectiveDate;  // 生效日期
    private Integer promptTokens;  //本次审查的输入 token 总量
    private Integer completionTokens;  //本次审查的输出 token 总量
    private Integer totalTokens;  //本次审查的总 token 总量
    private LocalDateTime reviewTime; // 审查时间
    private String reportFileName;  //审查报告文件名（用于台账下载）

    /** 原始文件名（去掉 agentmcp 存储时的随机前缀），用于识别同一合同的不同版本 */
    private String originalFileName;

    /** 本次审查使用的审查方案（立场/强度），非外键，方案改名后历史记录仍保留快照 */
    private Long reviewProfileId;
    private String reviewProfileName;
    /** PARTY_A / PARTY_B / NEUTRAL */
    private String reviewStance;
    /** LENIENT / STANDARD / STRICT */
    private String reviewStrictness;

    /**
     * 当次审查使用的 Playbook 规则集版本指纹。
     * 用于判据版本化：同指纹下审查结论可复算，规则升版即换指纹。
     */
    private String playbookVersion;

    /** 关联案件 id；审查时可绑定，未绑定为 null */
    @Column(name = "case_id")
    private Long caseId;

    /** 案件名称快照：案件改名后仍保留审查当时的名称 */
    @Column(name = "case_name", length = 256)
    private String caseName;
}