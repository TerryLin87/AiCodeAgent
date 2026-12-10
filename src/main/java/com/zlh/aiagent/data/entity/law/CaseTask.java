package com.zlh.aiagent.data.entity.law;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 案件任务：承办人待办事项，可关联截止日期，与期限一起进入逾期/到期提醒。
 */
@Data
@Entity
@Table(name = "case_task", indexes = {
        @Index(name = "idx_task_case", columnList = "caseId"),
        @Index(name = "idx_task_due", columnList = "status,dueDate")
})
public class CaseTask {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long caseId;

    @Column(nullable = false, length = 256)
    private String title;

    /** TODO / DOING / DONE / CANCELLED */
    private String status;

    /** HIGH / MEDIUM / LOW */
    private String priority;

    private String assignee;

    private LocalDate dueDate;

    @Column(columnDefinition = "TEXT")
    private String description;

    private String createdBy;

    private LocalDateTime completedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
