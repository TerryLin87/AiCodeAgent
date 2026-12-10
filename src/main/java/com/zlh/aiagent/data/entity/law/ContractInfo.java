package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "contract_info")
public class ContractInfo {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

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

    /**
     * 当次审查使用的 Playbook 规则集版本指纹。
     * 用于判据版本化：同指纹下审查结论可复算，规则升版即换指纹。
     */
    private String playbookVersion;
}