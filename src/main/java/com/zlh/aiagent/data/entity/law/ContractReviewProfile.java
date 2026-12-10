package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 合同审查方案：把“代表哪一方、审多严”固化成可复用配置。
 */
@Data
@Entity
@Table(name = "contract_review_profile")
public class ContractReviewProfile {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 128)
    private String name;

    /** PARTY_A / PARTY_B / NEUTRAL */
    private String stance;

    /** LENIENT / STANDARD / STRICT */
    private String strictness;

    @Column(columnDefinition = "TEXT")
    private String description;

    /** 追加到审查提示词中的额外要求 */
    @Column(columnDefinition = "TEXT")
    private String promptExtra;

    private Boolean active;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
