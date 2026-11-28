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
}