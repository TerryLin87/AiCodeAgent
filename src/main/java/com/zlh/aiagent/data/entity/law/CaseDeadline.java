package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 案件期限：开庭、举证、上诉、诉讼时效等关键日期，用于到期提醒。
 */
@Data
@Entity
@Table(name = "case_deadline", indexes = {
        @Index(name = "idx_deadline_case", columnList = "caseId"),
        @Index(name = "idx_deadline_due", columnList = "status,dueDate")
})
public class CaseDeadline {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long caseId;

    @Column(nullable = false, length = 256)
    private String title;

    /** HEARING / FILING / EVIDENCE / APPEAL / LIMITATION / PAYMENT / OTHER */
    private String deadlineType;

    private LocalDate dueDate;

    /** 提前提醒天数，默认 7 天 */
    private Integer remindDays;

    /** PENDING / DONE / CANCELLED */
    private String status;

    @Column(columnDefinition = "TEXT")
    private String note;

    private String createdBy;

    private LocalDateTime completedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
