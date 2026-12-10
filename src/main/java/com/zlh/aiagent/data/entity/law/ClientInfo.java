package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 全所客户档案：不再留在律师个人手里，作为立案与利益冲突检索的主数据。
 */
@Data
@Entity
@Table(name = "client_info", indexes = {
        @Index(name = "idx_client_name", columnList = "name"),
        @Index(name = "idx_client_tenant", columnList = "tenantId")
})
public class ClientInfo {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String tenantId;

    @Column(nullable = false, length = 256)
    private String name;

    /** 简称 */
    private String shortName;

    /** ENTERPRISE / INDIVIDUAL / GOVERNMENT / OTHER */
    private String clientType;

    /** 统一社会信用代码 */
    private String creditCode;

    /** 法定代表人 */
    private String legalRepresentative;

    private String contactName;
    private String contactPhone;
    private String address;

    /** 归属部门 */
    private String ownerDept;
    /** 归属律师/工号 */
    private String ownerUser;

    /** ACTIVE / INACTIVE */
    private String status;

    @Column(columnDefinition = "TEXT")
    private String remark;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
