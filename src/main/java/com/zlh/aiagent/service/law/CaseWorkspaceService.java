package com.zlh.aiagent.service.law;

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
import com.zlh.aiagent.utils.TenantContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 案件工作台：期限、任务与到期提醒。
 * 提醒为按需计算（看板打开时汇总），不做消息推送。
 */
@Service
public class CaseWorkspaceService {

    private static final Set<String> DEADLINE_TYPES = Set.of(
            "HEARING", "FILING", "EVIDENCE", "APPEAL", "LIMITATION", "PAYMENT", "OTHER");
    private static final Set<String> DEADLINE_STATUSES = Set.of("PENDING", "DONE", "CANCELLED");
    private static final Set<String> TASK_STATUSES = Set.of("TODO", "DOING", "DONE", "CANCELLED");
    private static final Set<String> TASK_PRIORITIES = Set.of("HIGH", "MEDIUM", "LOW");
    private static final List<String> OPEN_TASK_STATUSES = List.of("TODO", "DOING");
    private static final List<String> TASK_STATUS_ORDER = List.of("TODO", "DOING", "DONE", "CANCELLED");

    @Autowired
    private CaseInfoRepository caseRepository;

    @Autowired
    private CaseDeadlineRepository deadlineRepository;

    @Autowired
    private CaseTaskRepository taskRepository;

    @Autowired
    private CaseFileRepository fileRepository;

    @Autowired
    private CaseEvidenceRepository evidenceRepository;

    @Autowired
    private ContractInfoRepository contractRepository;

    public Map<String, Object> workspace(Long caseId) {
        requireCase(caseId);
        List<CaseDeadline> deadlines = deadlineRepository.findByCaseIdOrderByDueDateAscIdAsc(caseId);
        List<CaseTask> tasks = new ArrayList<>(taskRepository.findByCaseIdOrderByIdAsc(caseId));
        tasks.sort(taskOrder());
        List<CaseFile> files = fileRepository.findByCaseIdOrderByIdDesc(caseId);
        List<CaseEvidence> evidences = evidenceRepository.findByCaseIdOrderBySeqNoAscIdAsc(caseId);
        List<ContractInfo> contracts = contractRepository
                .findByCaseIdAndTenantIdOrderByReviewTimeDescIdDesc(caseId, TenantContext.current());

        LocalDate today = LocalDate.now();
        long pendingDeadlines = deadlines.stream()
                .filter(d -> "PENDING".equals(d.getStatus())).count();
        long doneDeadlines = deadlines.stream()
                .filter(d -> "DONE".equals(d.getStatus())).count();
        long overdueDeadlines = deadlines.stream()
                .filter(d -> "PENDING".equals(d.getStatus())
                        && d.getDueDate() != null && d.getDueDate().isBefore(today))
                .count();
        long openTasks = tasks.stream()
                .filter(t -> OPEN_TASK_STATUSES.contains(t.getStatus())).count();
        long doneTasks = tasks.stream()
                .filter(t -> "DONE".equals(t.getStatus())).count();
        long overdueTasks = tasks.stream()
                .filter(t -> OPEN_TASK_STATUSES.contains(t.getStatus())
                        && t.getDueDate() != null && t.getDueDate().isBefore(today))
                .count();
        CaseDeadline next = deadlines.stream()
                .filter(d -> "PENDING".equals(d.getStatus()) && d.getDueDate() != null)
                .min(Comparator.comparing(CaseDeadline::getDueDate))
                .orElse(null);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("pendingDeadlines", pendingDeadlines);
        summary.put("doneDeadlines", doneDeadlines);
        summary.put("overdueDeadlines", overdueDeadlines);
        summary.put("openTasks", openTasks);
        summary.put("doneTasks", doneTasks);
        summary.put("overdueTasks", overdueTasks);
        summary.put("nextDeadline", next == null ? null : Map.of(
                "id", next.getId(),
                "title", next.getTitle(),
                "deadlineType", next.getDeadlineType() == null ? "OTHER" : next.getDeadlineType(),
                "dueDate", next.getDueDate().toString()));
        summary.put("fileCount", (long) files.size());
        summary.put("evidenceCount", (long) evidences.size());
        summary.put("submittedEvidence", evidences.stream()
                .filter(e -> Boolean.TRUE.equals(e.getSubmitted())).count());
        summary.put("contractCount", (long) contracts.size());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deadlines", deadlines);
        result.put("tasks", tasks);
        result.put("files", files);
        result.put("evidences", evidences);
        result.put("contracts", contracts);
        result.put("summary", summary);
        return result;
    }

    @Transactional
    public CaseDeadline createDeadline(Long caseId, Map<String, Object> body) {
        requireCase(caseId);
        Map<String, Object> req = body == null ? Map.of() : body;
        CaseDeadline deadline = new CaseDeadline();
        deadline.setCaseId(caseId);
        applyDeadline(deadline, req, true);
        LocalDateTime now = LocalDateTime.now();
        deadline.setCreatedBy(createdBy(req));
        deadline.setCreatedAt(now);
        deadline.setUpdatedAt(now);
        return deadlineRepository.save(deadline);
    }

    @Transactional
    public CaseDeadline updateDeadline(Long caseId, Long deadlineId, Map<String, Object> body) {
        requireCase(caseId);
        CaseDeadline deadline = requireDeadline(caseId, deadlineId);
        applyDeadline(deadline, body == null ? Map.of() : body, false);
        deadline.setUpdatedAt(LocalDateTime.now());
        return deadlineRepository.save(deadline);
    }

    @Transactional
    public void deleteDeadline(Long caseId, Long deadlineId) {
        requireCase(caseId);
        deadlineRepository.delete(requireDeadline(caseId, deadlineId));
    }

    @Transactional
    public CaseTask createTask(Long caseId, Map<String, Object> body) {
        requireCase(caseId);
        Map<String, Object> req = body == null ? Map.of() : body;
        CaseTask task = new CaseTask();
        task.setCaseId(caseId);
        applyTask(task, req, true);
        LocalDateTime now = LocalDateTime.now();
        task.setCreatedBy(createdBy(req));
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        return taskRepository.save(task);
    }

    @Transactional
    public CaseTask updateTask(Long caseId, Long taskId, Map<String, Object> body) {
        requireCase(caseId);
        CaseTask task = requireTask(caseId, taskId);
        applyTask(task, body == null ? Map.of() : body, false);
        task.setUpdatedAt(LocalDateTime.now());
        return taskRepository.save(task);
    }

    @Transactional
    public void deleteTask(Long caseId, Long taskId) {
        requireCase(caseId);
        taskRepository.delete(requireTask(caseId, taskId));
    }

    public Map<String, Object> reminders(int days) {
        int window = Math.min(Math.max(days, 1), 30);
        LocalDate today = LocalDate.now();
        LocalDate until = today.plusDays(window);

        List<CaseDeadline> overdueDeadlines = deadlineRepository
                .findByStatusAndDueDateBeforeOrderByDueDateAsc("PENDING", today);
        List<CaseDeadline> dueSoonDeadlines = deadlineRepository
                .findByStatusAndDueDateBetweenOrderByDueDateAsc("PENDING", today, until);
        List<CaseTask> overdueTasks = taskRepository
                .findByStatusInAndDueDateBeforeOrderByDueDateAsc(OPEN_TASK_STATUSES, today);
        List<CaseTask> dueSoonTasks = taskRepository
                .findByStatusInAndDueDateBetweenOrderByDueDateAsc(OPEN_TASK_STATUSES, today, until);

        Set<Long> caseIds = new HashSet<>();
        for (CaseDeadline deadline : overdueDeadlines) {
            caseIds.add(deadline.getCaseId());
        }
        for (CaseDeadline deadline : dueSoonDeadlines) {
            caseIds.add(deadline.getCaseId());
        }
        for (CaseTask task : overdueTasks) {
            caseIds.add(task.getCaseId());
        }
        for (CaseTask task : dueSoonTasks) {
            caseIds.add(task.getCaseId());
        }
        Map<Long, CaseInfo> activeCases = loadActiveCases(caseIds);

        List<Map<String, Object>> overdueDeadlineRows = mapDeadlines(overdueDeadlines, activeCases);
        List<Map<String, Object>> dueSoonDeadlineRows = mapDeadlines(dueSoonDeadlines, activeCases);
        List<Map<String, Object>> overdueTaskRows = mapTasks(overdueTasks, activeCases);
        List<Map<String, Object>> dueSoonTaskRows = mapTasks(dueSoonTasks, activeCases);

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("overdueDeadlines", overdueDeadlineRows.size());
        counts.put("dueSoonDeadlines", dueSoonDeadlineRows.size());
        counts.put("overdueTasks", overdueTaskRows.size());
        counts.put("dueSoonTasks", dueSoonTaskRows.size());
        counts.put("total", overdueDeadlineRows.size() + dueSoonDeadlineRows.size()
                + overdueTaskRows.size() + dueSoonTaskRows.size());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("today", today.toString());
        result.put("days", window);
        result.put("overdueDeadlines", overdueDeadlineRows);
        result.put("dueSoonDeadlines", dueSoonDeadlineRows);
        result.put("overdueTasks", overdueTaskRows);
        result.put("dueSoonTasks", dueSoonTaskRows);
        result.put("counts", counts);
        return result;
    }

    private void applyDeadline(CaseDeadline deadline, Map<String, Object> body, boolean creating) {
        if (creating || body.containsKey("title")) {
            String title = text(body.get("title"));
            if (isBlank(title)) {
                throw new IllegalArgumentException("期限事项不能为空");
            }
            deadline.setTitle(title.trim());
        }
        if (creating || body.containsKey("deadlineType")) {
            deadline.setDeadlineType(normalize(body.get("deadlineType"), DEADLINE_TYPES,
                    "OTHER", "非法期限类型"));
        }
        if (creating || body.containsKey("dueDate")) {
            String dueDate = text(body.get("dueDate"));
            if (isBlank(dueDate)) {
                throw new IllegalArgumentException("到期日不能为空");
            }
            deadline.setDueDate(parseDate(dueDate, "到期日格式应为 yyyy-MM-dd"));
        }
        if (body.containsKey("remindDays")) {
            deadline.setRemindDays(parseRemindDays(body.get("remindDays")));
        } else if (creating) {
            deadline.setRemindDays(7);
        }
        if (body.containsKey("note")) {
            deadline.setNote(trimToNull(text(body.get("note"))));
        }
        if (creating) {
            deadline.setStatus("PENDING");
            deadline.setCompletedAt(null);
            return;
        }
        if (body.containsKey("status")) {
            deadline.setStatus(normalize(body.get("status"), DEADLINE_STATUSES,
                    null, "非法期限状态"));
        }
        if ("DONE".equals(deadline.getStatus())) {
            if (deadline.getCompletedAt() == null) {
                deadline.setCompletedAt(LocalDateTime.now());
            }
        } else {
            deadline.setCompletedAt(null);
        }
    }

    private void applyTask(CaseTask task, Map<String, Object> body, boolean creating) {
        if (creating || body.containsKey("title")) {
            String title = text(body.get("title"));
            if (isBlank(title)) {
                throw new IllegalArgumentException("任务标题不能为空");
            }
            task.setTitle(title.trim());
        }
        if (creating || body.containsKey("priority")) {
            task.setPriority(normalize(body.get("priority"), TASK_PRIORITIES,
                    "MEDIUM", "非法任务优先级"));
        }
        if (body.containsKey("assignee")) {
            task.setAssignee(trimToNull(text(body.get("assignee"))));
        }
        if (body.containsKey("dueDate")) {
            String dueDate = text(body.get("dueDate"));
            task.setDueDate(isBlank(dueDate) ? null : parseDate(dueDate, "截止日期格式应为 yyyy-MM-dd"));
        }
        if (body.containsKey("description")) {
            task.setDescription(trimToNull(text(body.get("description"))));
        }
        if (creating) {
            task.setStatus("TODO");
            task.setCompletedAt(null);
            return;
        }
        if (body.containsKey("status")) {
            task.setStatus(normalize(body.get("status"), TASK_STATUSES,
                    null, "非法任务状态"));
        }
        if ("DONE".equals(task.getStatus())) {
            if (task.getCompletedAt() == null) {
                task.setCompletedAt(LocalDateTime.now());
            }
        } else {
            task.setCompletedAt(null);
        }
    }

    private Map<Long, CaseInfo> loadActiveCases(Set<Long> caseIds) {
        if (caseIds.isEmpty()) {
            return Map.of();
        }
        String tenant = TenantContext.current();
        Map<Long, CaseInfo> result = new HashMap<>();
        for (CaseInfo info : caseRepository.findAllById(caseIds)) {
            if (!"CLOSED".equals(info.getStatus()) && tenant.equals(info.getTenantId())) {
                result.put(info.getId(), info);
            }
        }
        return result;
    }

    private List<Map<String, Object>> mapDeadlines(List<CaseDeadline> deadlines,
                                                   Map<Long, CaseInfo> cases) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (CaseDeadline deadline : deadlines) {
            CaseInfo info = cases.get(deadline.getCaseId());
            if (info == null) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", deadline.getId());
            row.put("caseId", info.getId());
            row.put("caseNo", info.getCaseNo());
            row.put("caseName", info.getCaseName());
            row.put("title", deadline.getTitle());
            row.put("deadlineType", deadline.getDeadlineType());
            row.put("dueDate", deadline.getDueDate() == null
                    ? null : deadline.getDueDate().toString());
            row.put("remindDays", deadline.getRemindDays());
            row.put("status", deadline.getStatus());
            rows.add(row);
        }
        return rows;
    }

    private List<Map<String, Object>> mapTasks(List<CaseTask> tasks, Map<Long, CaseInfo> cases) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (CaseTask task : tasks) {
            CaseInfo info = cases.get(task.getCaseId());
            if (info == null) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", task.getId());
            row.put("caseId", info.getId());
            row.put("caseNo", info.getCaseNo());
            row.put("caseName", info.getCaseName());
            row.put("title", task.getTitle());
            row.put("priority", task.getPriority());
            row.put("assignee", task.getAssignee());
            row.put("dueDate", task.getDueDate() == null ? null : task.getDueDate().toString());
            row.put("status", task.getStatus());
            rows.add(row);
        }
        return rows;
    }

    private CaseInfo requireCase(Long caseId) {
        return caseRepository.findByIdAndTenantId(caseId, TenantContext.current())
                .orElseThrow(() -> new IllegalArgumentException("案件不存在: " + caseId));
    }

    private CaseDeadline requireDeadline(Long caseId, Long deadlineId) {
        CaseDeadline deadline = deadlineRepository.findById(deadlineId)
                .orElseThrow(() -> new IllegalArgumentException("期限不存在: " + deadlineId));
        if (!Objects.equals(caseId, deadline.getCaseId())) {
            throw new IllegalArgumentException("期限不属于该案件");
        }
        return deadline;
    }

    private CaseTask requireTask(Long caseId, Long taskId) {
        CaseTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException("任务不存在: " + taskId));
        if (!Objects.equals(caseId, task.getCaseId())) {
            throw new IllegalArgumentException("任务不属于该案件");
        }
        return task;
    }

    private static Comparator<CaseTask> taskOrder() {
        return Comparator
                .comparingInt((CaseTask task) -> {
                    String status = task.getStatus() == null ? "TODO" : task.getStatus();
                    int index = TASK_STATUS_ORDER.indexOf(status);
                    return index < 0 ? TASK_STATUS_ORDER.size() : index;
                })
                .thenComparing(CaseTask::getDueDate,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(CaseTask::getId,
                        Comparator.nullsLast(Comparator.naturalOrder()));
    }

    private static String normalize(Object value, Set<String> allowed,
                                    String defaultValue, String errorMessage) {
        String normalized = text(value);
        normalized = normalized == null ? "" : normalized.trim().toUpperCase(Locale.ROOT);
        if (normalized.isEmpty() && defaultValue != null) {
            return defaultValue;
        }
        if (!allowed.contains(normalized)) {
            throw new IllegalArgumentException(errorMessage + ": " + value);
        }
        return normalized;
    }

    private static Integer parseRemindDays(Object value) {
        String raw = text(value);
        if (isBlank(raw)) {
            return 7;
        }
        try {
            int days = Integer.parseInt(raw.trim());
            if (days < 0 || days > 30) {
                throw new IllegalArgumentException("提醒天数应为 0-30 的整数");
            }
            return days;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("提醒天数应为 0-30 的整数");
        }
    }

    private static LocalDate parseDate(String value, String errorMessage) {
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(errorMessage);
        }
    }

    private static String createdBy(Map<String, Object> body) {
        String createdBy = trimToNull(text(body.get("createdBy")));
        return createdBy == null ? "系统" : createdBy;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String trimToNull(String value) {
        return isBlank(value) ? null : value.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
