package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;
import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "sys_user", uniqueConstraints = @UniqueConstraint(columnNames = "username"))
public class User {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String username;

    /** BCrypt 密文 */
    @Column(nullable = false, length = 128)
    private String password;

    private String displayName;

    /** ADMIN / LAWYER */
    private String role;

    private String tenantId;

    private LocalDateTime createdAt;
}