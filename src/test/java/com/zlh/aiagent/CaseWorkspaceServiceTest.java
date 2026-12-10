package com.zlh.aiagent;

import com.zlh.aiagent.data.entity.law.CaseDeadline;
import com.zlh.aiagent.data.entity.law.CaseEvidence;
import com.zlh.aiagent.data.entity.law.CaseFile;
import com.zlh.aiagent.data.entity.law.CaseInfo;
import com.zlh.aiagent.data.entity.law.CaseTask;
import com.zlh.aiagent.data.entity.law.ContractInfo;
import com.zlh.aiagent.jpa.law.CaseDeadlineRepository;
import com.zlh.aiagent.jpa.law.CaseEvidenceRepository;
import com.zlh.aiagent.jpa.law.CaseFileRepository;
import com.zlh.aiagent.jpa.law.CaseInfoRepository;
import com.zlh.aiagent.jpa.law.CaseTaskRepository;
import com.zlh.aiagent.jpa.law.ContractInfoRepository;
import com.zlh.aiagent.service.law.CaseWorkspaceService;
import com.zlh.aiagent.utils.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 案件工作台单测：期限/任务 CRUD 校验、完成状态回写与提醒分组。
 */
@ExtendWith(MockitoExtension.class)
class CaseWorkspaceServiceTest {

    @Mock
    private CaseInfoRepository caseRepository;

    @Mock
    private CaseDeadlineRepository deadlineRepository;

    @Mock
    private CaseTaskRepository taskRepository;

    @Mock
    private CaseFileRepository fileRepository;

    @Mock
    private CaseEvidenceRepository evidenceRepository;

    @Mock
    private ContractInfoRepository contractRepository;

    @InjectMocks
    private CaseWorkspaceService service;

    @BeforeEach
    void setUp() {
        UserContext.set(1L, "tester", "ADMIN", "default");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void 新建期限_补齐默认值与创建人() {
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L, "ACTIVE")));
        when(deadlineRepository.save(any(CaseDeadline.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        CaseDeadline saved = service.createDeadline(1L, Map.of(
                "title", " 提交答辩状 ",
                "deadlineType", "hearing",
                "dueDate", "2026-12-20"));

        assertEquals("提交答辩状", saved.getTitle());
        assertEquals("HEARING", saved.getDeadlineType());
        assertEquals(LocalDate.of(2026, 12, 20), saved.getDueDate());
        assertEquals(7, saved.getRemindDays());
        assertEquals("PENDING", saved.getStatus());
        assertEquals("系统", saved.getCreatedBy());
        assertNull(saved.getCompletedAt());
    }

    @Test
    void 新建期限_缺少到期日拒绝() {
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L, "ACTIVE")));

        assertThrows(IllegalArgumentException.class,
                () -> service.createDeadline(1L, Map.of("title", "开庭")));
        verify(deadlineRepository, never()).save(any());
    }

    @Test
    void 新建期限_非法类型拒绝() {
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L, "ACTIVE")));

        assertThrows(IllegalArgumentException.class, () -> service.createDeadline(1L, Map.of(
                "title", "开庭",
                "deadlineType", "TRIAL",
                "dueDate", "2026-12-20")));
        verify(deadlineRepository, never()).save(any());
    }

    @Test
    void 更新期限_完成写入时间_重开清空() {
        CaseDeadline deadline = deadline(5L, 1L, "PENDING");
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L, "ACTIVE")));
        when(deadlineRepository.findById(5L)).thenReturn(Optional.of(deadline));
        when(deadlineRepository.save(any(CaseDeadline.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        CaseDeadline done = service.updateDeadline(1L, 5L, Map.of("status", "done"));
        assertEquals("DONE", done.getStatus());
        assertNotNull(done.getCompletedAt());

        CaseDeadline reopened = service.updateDeadline(1L, 5L, Map.of("status", "PENDING"));
        assertEquals("PENDING", reopened.getStatus());
        assertNull(reopened.getCompletedAt());
    }

    @Test
    void 更新期限_跨案件拒绝() {
        CaseDeadline deadline = deadline(5L, 2L, "PENDING");
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L, "ACTIVE")));
        when(deadlineRepository.findById(5L)).thenReturn(Optional.of(deadline));

        assertThrows(IllegalArgumentException.class,
                () -> service.updateDeadline(1L, 5L, Map.of("title", "改标题")));
        verify(deadlineRepository, never()).save(any());
    }

    @Test
    void 更新期限_非法状态拒绝() {
        CaseDeadline deadline = deadline(5L, 1L, "PENDING");
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L, "ACTIVE")));
        when(deadlineRepository.findById(5L)).thenReturn(Optional.of(deadline));

        assertThrows(IllegalArgumentException.class,
                () -> service.updateDeadline(1L, 5L, Map.of("status", "FINISHED")));
        verify(deadlineRepository, never()).save(any());
    }

    @Test
    void 新建任务_默认待办与中优先级() {
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L, "ACTIVE")));
        when(taskRepository.save(any(CaseTask.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        CaseTask saved = service.createTask(1L, Map.of("title", "整理证据清单"));

        assertEquals("TODO", saved.getStatus());
        assertEquals("MEDIUM", saved.getPriority());
        assertNull(saved.getDueDate());
        assertNull(saved.getAssignee());
        assertEquals("系统", saved.getCreatedBy());
    }

    @Test
    void 更新任务_归一优先级_完成写入时间() {
        CaseTask task = task(7L, 1L, "TODO");
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L, "ACTIVE")));
        when(taskRepository.findById(7L)).thenReturn(Optional.of(task));
        when(taskRepository.save(any(CaseTask.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        CaseTask doing = service.updateTask(1L, 7L, Map.of(
                "priority", "high",
                "dueDate", "2026-12-15",
                "status", "doing"));
        assertEquals("HIGH", doing.getPriority());
        assertEquals("DOING", doing.getStatus());
        assertEquals(LocalDate.of(2026, 12, 15), doing.getDueDate());
        assertNull(doing.getCompletedAt());

        CaseTask done = service.updateTask(1L, 7L, Map.of("status", "DONE"));
        assertNotNull(done.getCompletedAt());
    }

    @Test
    void 提醒_逾期与临近分组_过滤已结案() {
        LocalDate today = LocalDate.now();
        CaseDeadline overdue = deadline(1L, 1L, "PENDING");
        overdue.setDueDate(today.minusDays(2));
        CaseDeadline soonOfClosedCase = deadline(2L, 2L, "PENDING");
        soonOfClosedCase.setDueDate(today.plusDays(2));
        CaseTask overdueTask = task(3L, 1L, "TODO");
        overdueTask.setDueDate(today.minusDays(1));
        CaseTask soonTask = task(4L, 1L, "DOING");
        soonTask.setDueDate(today.plusDays(3));

        when(deadlineRepository.findByStatusAndDueDateBeforeOrderByDueDateAsc("PENDING", today))
                .thenReturn(List.of(overdue));
        when(deadlineRepository.findByStatusAndDueDateBetweenOrderByDueDateAsc(
                "PENDING", today, today.plusDays(7))).thenReturn(List.of(soonOfClosedCase));
        when(taskRepository.findByStatusInAndDueDateBeforeOrderByDueDateAsc(any(), eq(today)))
                .thenReturn(List.of(overdueTask));
        when(taskRepository.findByStatusInAndDueDateBetweenOrderByDueDateAsc(
                any(), eq(today), eq(today.plusDays(7)))).thenReturn(List.of(soonTask));
        when(caseRepository.findAllById(any())).thenReturn(List.of(
                caseInfo(1L, "ACTIVE"), caseInfo(2L, "CLOSED")));

        Map<String, Object> result = service.reminders(7);

        List<?> overdueDeadlines = (List<?>) result.get("overdueDeadlines");
        assertEquals(1, overdueDeadlines.size());
        Map<?, ?> first = (Map<?, ?>) overdueDeadlines.get(0);
        assertEquals("案件1", first.get("caseName"));
        assertEquals("CASE-1", first.get("caseNo"));
        assertEquals(0, ((List<?>) result.get("dueSoonDeadlines")).size());
        assertEquals(1, ((List<?>) result.get("overdueTasks")).size());
        assertEquals(1, ((List<?>) result.get("dueSoonTasks")).size());

        Map<?, ?> counts = (Map<?, ?>) result.get("counts");
        assertEquals(3, counts.get("total"));
    }

    @Test
    void 工作台汇总_待办与最近期限() {
        LocalDate today = LocalDate.now();
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L, "ACTIVE")));
        CaseDeadline overdue = deadline(1L, 1L, "PENDING");
        overdue.setDueDate(today.minusDays(1));
        CaseDeadline soon = deadline(2L, 1L, "PENDING");
        soon.setDueDate(today.plusDays(3));
        CaseDeadline done = deadline(3L, 1L, "DONE");
        done.setDueDate(today.plusDays(5));
        when(deadlineRepository.findByCaseIdOrderByDueDateAscIdAsc(1L))
                .thenReturn(List.of(overdue, soon, done));

        CaseTask doneTask = task(3L, 1L, "DONE");
        CaseTask todo = task(1L, 1L, "TODO");
        todo.setDueDate(today.minusDays(1));
        CaseTask doing = task(2L, 1L, "DOING");
        when(taskRepository.findByCaseIdOrderByIdAsc(1L))
                .thenReturn(List.of(doneTask, todo, doing));

        CaseFile file = new CaseFile();
        file.setId(1L);
        file.setCaseId(1L);
        CaseEvidence evidence = new CaseEvidence();
        evidence.setId(1L);
        evidence.setCaseId(1L);
        evidence.setSubmitted(true);
        evidence.setSeqNo(1);
        ContractInfo contract = new ContractInfo();
        contract.setId(9L);
        contract.setCaseId(1L);
        when(fileRepository.findByCaseIdOrderByIdDesc(1L)).thenReturn(List.of(file));
        when(evidenceRepository.findByCaseIdOrderBySeqNoAscIdAsc(1L)).thenReturn(List.of(evidence));
        when(contractRepository.findByCaseIdAndTenantIdOrderByReviewTimeDescIdDesc(1L, "default"))
                .thenReturn(List.of(contract));

        Map<String, Object> workspace = service.workspace(1L);
        Map<?, ?> summary = (Map<?, ?>) workspace.get("summary");

        assertEquals(2L, summary.get("pendingDeadlines"));
        assertEquals(1L, summary.get("overdueDeadlines"));
        assertEquals(2L, summary.get("openTasks"));
        assertEquals(1L, summary.get("overdueTasks"));
        assertEquals(1L, summary.get("fileCount"));
        assertEquals(1L, summary.get("evidenceCount"));
        assertEquals(1L, summary.get("submittedEvidence"));
        assertEquals(1L, summary.get("contractCount"));
        Map<?, ?> next = (Map<?, ?>) summary.get("nextDeadline");
        assertEquals(1L, next.get("id"));

        List<?> tasks = (List<?>) workspace.get("tasks");
        assertEquals("TODO", ((CaseTask) tasks.get(0)).getStatus());
        assertEquals("DOING", ((CaseTask) tasks.get(1)).getStatus());
        assertEquals("DONE", ((CaseTask) tasks.get(2)).getStatus());
        assertEquals(1, ((List<?>) workspace.get("files")).size());
        assertEquals(1, ((List<?>) workspace.get("evidences")).size());
        assertEquals(1, ((List<?>) workspace.get("contracts")).size());
    }

    private static CaseInfo caseInfo(Long id, String status) {
        CaseInfo info = new CaseInfo();
        info.setId(id);
        info.setCaseNo("CASE-" + id);
        info.setCaseName("案件" + id);
        info.setStatus(status);
        info.setTenantId("default");
        return info;
    }

    private static CaseDeadline deadline(Long id, Long caseId, String status) {
        CaseDeadline deadline = new CaseDeadline();
        deadline.setId(id);
        deadline.setCaseId(caseId);
        deadline.setTitle("期限" + id);
        deadline.setDeadlineType("OTHER");
        deadline.setStatus(status);
        return deadline;
    }

    private static CaseTask task(Long id, Long caseId, String status) {
        CaseTask task = new CaseTask();
        task.setId(id);
        task.setCaseId(caseId);
        task.setTitle("任务" + id);
        task.setPriority("MEDIUM");
        task.setStatus(status);
        return task;
    }
}
