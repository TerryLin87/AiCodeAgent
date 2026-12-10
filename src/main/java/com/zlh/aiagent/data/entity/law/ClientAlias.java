package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 客户别名：简称、曾用名、字号等，用于利益冲突的精确与模糊比对。
 */
@Data
@Entity
@Table(name = "client_alias", indexes = {
        @Index(name = "idx_alias_norm", columnList = "normalizedName"),
        @Index(name = "idx_alias_client", columnList = "clientId")
})
public class ClientAlias {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long clientId;

    @Column(nullable = false, length = 256)
    private String aliasName;

    @Column(nullable = false, length = 256)
    private String normalizedName;

    /** SHORT / FORMER / OTHER */
    private String aliasType;

    private LocalDateTime createdAt;
}
