package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.entity.law.ReviewTask;
import com.zlh.aiagent.data.entity.law.RiskItem;
import com.zlh.aiagent.jpa.law.ReviewTaskRepository;
import com.zlh.aiagent.jpa.law.RiskItemRepository;
import com.zlh.aiagent.service.common.IdempotencyService;
import com.zlh.aiagent.utils.ReviewTrace;
import com.zlh.aiagent.utils.TenantContext;
import com.zlh.aiagent.utils.UserContext;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * 异步合同审查：提交任务即返回，后台线程跑流水线，前端轮询进度。
 * 单飞锁与同步/流式接口共用（key = contract-review:filePath），避免同一合同并发审查。
 */
@Slf4j
@Service
public class ReviewTaskService {

    private static final List<String> ACTIVE_STATUSES = List.of("QUEUED", "RUNNING");
    private static final int ERROR_MAX_CHARS = 500;

    @Autowired
    private ReviewTaskRepository taskRepository;

    @Autowired
    private ContractReviewAgentService reviewService;

    @Autowired
    private RiskItemRepository riskItemRepository;

    @Autowired
    private IdempotencyService idempotencyService;

    /** 审查是重任务，单线程串行执行，避免并发审查把模型与内存打满 */
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "review-async");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
    }

    public Map<String, Object> submit(String filePath, Long profileId, Long caseId) {
        if (filePath == null || filePath.isBlank()) {
            throw new IllegalArgumentException("filePath 不能为空");
        }
        String tenant = TenantContext.current();

        // 同一文件已在队列/执行中：直接返回已有任务，前端继续轮询即可
        Optional<ReviewTask> existing = taskRepository
                .findTopByTenantIdAndFilePathAndStatusInOrderByIdDesc(tenant, filePath, ACTIVE_STATUSES);
        if (existing.isPresent()) {
            return brief(existing.get(), true);
        }

        String reviewKey = IdempotencyService.key("contract-review", filePath);
        if (!idempotencyService.claim(reviewKey).acquired()) {
            existing = taskRepository
                    .findTopByTenantIdAndFilePathAndStatusInOrderByIdDesc(tenant, filePath, ACTIVE_STATUSES);
            if (existing.isPresent()) {
                return brief(existing.get(), true);
            }
            return Map.of("success", false, "message", "该合同正在审查中，请勿重复提交");
        }

        ReviewTask task = new ReviewTask();
        task.setTenantId(tenant);
        task.setFilePath(filePath);
        task.setProfileId(profileId);
        task.setCaseId(caseId);
        task.setStatus("QUEUED");
        task.setProgress("已提交，等待执行...");
        task.setCreatedBy(UserContext.getUsername());
        task.setTraceId(ReviewTrace.current());
        task.setCreatedAt(LocalDateTime.now());
        task.setUpdatedAt(LocalDateTime.now());
        taskRepository.save(task);

        Long taskId = task.getId();
        try {
            executor.execute(() -> runTask(taskId));
        } catch (RejectedExecutionException e) {
            idempotencyService.release(reviewKey);
            task.setStatus("FAILED");
            task.setProgress("审查失败");
            task.setErrorMessage("系统繁忙，请稍后重试");
            task.setUpdatedAt(LocalDateTime.now());
            taskRepository.save(task);
            return Map.of("success", false, "message", "系统繁忙，请稍后重试");
        }
        log.info("[异步审查] 任务已提交: taskId={}, file={}, tenant={}", taskId, filePath, tenant);
        return brief(task, false);
    }

    /** 后台执行入口；包级可见便于单测直接调用而不依赖线程池时序 */
    void runTask(Long taskId) {
        ReviewTask task = taskRepository.findById(taskId).orElse(null);
        if (task == null) {
            return;
        }
        String reviewKey = IdempotencyService.key("contract-review", task.getFilePath());
        ReviewTrace.begin("合同审查-异步", task.getTraceId());
        try {
            updateProgress(task, "审查任务已启动...");

            ContractReviewAgentService.ReviewPipelineResult result = reviewService.runReviewPipeline(
                    task.getFilePath(), task.getProfileId(), task.getCaseId(), task.getTenantId(),
                    msg -> updateProgress(task, msg));

            task.setStatus("DONE");
            task.setProgress("审查完成");
            task.setContractId(result.contractId);
            task.setReportFileName(result.fileName);
            task.setPromptTokens(result.promptTokens);
            task.setCompletionTokens(result.completionTokens);
            task.setRiskCount(result.risks == null ? 0 : result.risks.size());
            task.setUpdatedAt(LocalDateTime.now());
            taskRepository.save(task);

            ReviewTrace.end("mode", "async",
                    "riskCount", task.getRiskCount(),
                    "tokenIn", result.promptTokens, "tokenOut", result.completionTokens,
                    "file", result.fileName);
            log.info("[异步审查] 完成: taskId={}, contractId={}, risks={}",
                    taskId, result.contractId, task.getRiskCount());
        } catch (Exception e) {
            log.error("[异步审查] 失败: taskId={}", taskId, e);
            ReviewTrace.error("异步审查异常", e);
            ReviewTrace.clear();
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            task.setStatus("FAILED");
            task.setProgress("审查失败");
            task.setErrorMessage(msg.length() > ERROR_MAX_CHARS ? msg.substring(0, ERROR_MAX_CHARS) : msg);
            task.setUpdatedAt(LocalDateTime.now());
            taskRepository.save(task);
        } finally {
            idempotencyService.release(reviewKey);
        }
    }

    public Map<String, Object> poll(Long id) {
        ReviewTask task = taskRepository.findByIdAndTenantId(id, TenantContext.current())
                .orElseThrow(() -> new IllegalArgumentException("审查任务不存在: " + id));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("id", task.getId());
        result.put("status", task.getStatus());
        result.put("progress", task.getProgress());
        result.put("error", task.getErrorMessage());
        result.put("fileName", task.getReportFileName());
        result.put("contractId", task.getContractId());
        result.put("riskCount", task.getRiskCount());
        result.put("promptTokens", task.getPromptTokens());
        result.put("completionTokens", task.getCompletionTokens());
        result.put("traceId", task.getTraceId());
        result.put("createdAt", task.getCreatedAt());
        result.put("updatedAt", task.getUpdatedAt());
        if ("DONE".equals(task.getStatus()) && task.getContractId() != null) {
            List<RiskItem> risks = riskItemRepository.findByContractIdOrdered(task.getContractId());
            result.put("risks", risks);
        }
        return result;
    }

    private void updateProgress(ReviewTask task, String message) {
        task.setStatus("RUNNING");
        task.setProgress(message);
        task.setUpdatedAt(LocalDateTime.now());
        taskRepository.save(task);
    }

    private Map<String, Object> brief(ReviewTask task, boolean deduplicated) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("id", task.getId());
        result.put("status", task.getStatus());
        result.put("progress", task.getProgress());
        result.put("deduplicated", deduplicated);
        return result;
    }
}
