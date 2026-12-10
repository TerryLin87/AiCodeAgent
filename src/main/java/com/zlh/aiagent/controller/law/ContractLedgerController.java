package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.data.entity.law.CaseInfo;
import com.zlh.aiagent.data.entity.law.ContractInfo;
import com.zlh.aiagent.data.entity.law.RiskItem;
import com.zlh.aiagent.jpa.law.CaseInfoRepository;
import com.zlh.aiagent.jpa.law.ContractInfoRepository;
import com.zlh.aiagent.jpa.law.RiskItemRepository;
import com.zlh.aiagent.service.law.RiskReviewService;
import com.zlh.aiagent.utils.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;

@Slf4j
@RestController
@RequestMapping("/api/contract")
public class ContractLedgerController {

    @Autowired
    private ContractInfoRepository repo;

    @Autowired
    private RiskItemRepository riskItemRepository;

    @Autowired
    private RiskReviewService riskReviewService;

    @Autowired
    private CaseInfoRepository caseRepository;

    /**
     * 审查记录与案件绑定/解绑：caseId 为空表示解绑。
     * 保存案件名称快照，案件改名后台账仍展示审查当时的名称。
     */
    @PutMapping("/{id}/case")
    public Map<String, Object> bindCase(@PathVariable Long id,
                                        @RequestBody(required = false) Map<String, Object> body) {
        String tenant = TenantContext.current();
        ContractInfo info = repo.findByIdAndTenantId(id, tenant).orElse(null);
        if (info == null) {
            return Map.of("success", false, "message", "审查记录不存在: " + id);
        }
        Object raw = body == null ? null : body.get("caseId");
        String text = raw == null ? "" : String.valueOf(raw).trim();
        if (text.isEmpty() || "null".equalsIgnoreCase(text)) {
            info.setCaseId(null);
            info.setCaseName(null);
            repo.save(info);
            return Map.of("success", true);
        }
        Long caseId;
        try {
            caseId = Long.valueOf(text);
        } catch (NumberFormatException e) {
            return Map.of("success", false, "message", "案件 id 非法: " + text);
        }
        CaseInfo caseInfo = caseRepository.findByIdAndTenantId(caseId, tenant).orElse(null);
        if (caseInfo == null) {
            return Map.of("success", false, "message", "案件不存在: " + caseId);
        }
        info.setCaseId(caseInfo.getId());
        info.setCaseName(caseInfo.getCaseName());
        repo.save(info);
        return Map.of("success", true);
    }

    /**
     * 某次审查的结构化风险清单（高→中→低）。
     *
     * <p>供台账回看时渲染"风险卡片"并定位合同原文；同时返回复核进度
     * （待复核 / 已采纳 / 已忽略 / 完成百分比）。可用 status 参数只取某一类，
     * 便于前端做"只看待复核"的筛选视图。</p>
     */
    @GetMapping("/{id}/risks")
    public Map<String, Object> risks(@PathVariable Long id,
                                     @RequestParam(required = false) String status) {
        if (repo.findByIdAndTenantId(id, TenantContext.current()).isEmpty()) {
            return Map.of("success", false, "message", "审查记录不存在: " + id);
        }
        List<RiskItem> all = riskItemRepository.findByContractIdOrdered(id);
        List<RiskItem> list = all;
        if (status != null && !status.isBlank()) {
            String wanted = status.trim().toUpperCase(Locale.ROOT);
            list = all.stream()
                    .filter(r -> wanted.equals(RiskReviewService.statusOf(r)))
                    .toList();
        }
        Map<String, Object> m = new HashMap<>();
        m.put("total", list.size());
        m.put("high", list.stream().filter(r -> "HIGH".equals(r.getRiskLevel())).count());
        m.put("medium", list.stream().filter(r -> "MEDIUM".equals(r.getRiskLevel())).count());
        m.put("low", list.stream().filter(r -> "LOW".equals(r.getRiskLevel())).count());
        // 复核进度始终按“该合同全部风险项”统计，不受 status 筛选影响
        m.put("review", riskReviewService.summarize(all));
        m.put("list", list);
        return m;
    }

    /**
     * 全局待复核工作台：跨合同汇总待复核风险（律师首页“收件箱”）。
     *
     * <p>支持分页与风险等级过滤（riskLevel=HIGH/MEDIUM/LOW），返回结果按
     * 高→中→低、最新审查优先排序，并附带全局待复核统计。每条风险带上
     * 合同摘要（甲乙方、审查时间、报告文件名），前端无需再逐条反查。</p>
     */
    @GetMapping("/risks/pending")
    public Map<String, Object> pendingRisks(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String riskLevel) {
        return riskReviewService.pendingInbox(page, size, riskLevel);
    }

    /**
     * 审查质量统计：基于律师复核反馈计算误报率、准确率与复核覆盖率。
     *
     * <p>误报只统计“忽略并标记误报”的项；未标记误报的忽略视为业务可接受。
     * 该口径用于评估 AI 检出质量，不替代人工判断。</p>
     */
    @GetMapping("/review-quality")
    public Map<String, Object> reviewQuality() {
        return riskReviewService.qualityStats();
    }

    /**
     * 单条风险复核：采纳 / 忽略 / 重新打回待复核。
     *
     * <p>请求体：{@code {"status":"ACCEPTED|IGNORED|PENDING", "reviewer":"张三", "comment":"..."}}。
     * 采纳/忽略必须提供复核人，满足律所审计追溯要求。</p>
     */
    @PutMapping("/risks/{riskId}/review")
    public Map<String, Object> reviewRisk(@PathVariable Long riskId,
                                          @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> req = body == null ? Map.of() : body;
        try {
            RiskItem updated = riskReviewService.review(
                    riskId, asText(req.get("status")), asText(req.get("reviewer")),
                    asText(req.get("comment")), parseBoolean(req.get("falsePositive")));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("success", true);
            m.put("risk", updated);
            m.put("review", riskReviewService.summarize(
                    riskItemRepository.findByContractIdOrdered(updated.getContractId())));
            return m;
        } catch (IllegalArgumentException | NoSuchElementException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    /**
     * 批量复核：一次处置同一审查记录下的多条风险。
     *
     * <p>请求体：{@code {"riskIds":[1,2,3], "status":"ACCEPTED", "reviewer":"张三", "comment":"..."}}。
     * 全部 id 校验通过才落库，避免部分成功导致台账进度不一致。</p>
     */
    @PostMapping("/{id}/risks/batch-review")
    public Map<String, Object> batchReviewRisks(@PathVariable Long id,
                                                @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> req = body == null ? Map.of() : body;
        try {
            if (repo.findByIdAndTenantId(id, TenantContext.current()).isEmpty()) {
                return Map.of("success", false, "message", "审查记录不存在: " + id);
            }
            List<Long> ids = parseRiskIds(req.get("riskIds"));
            List<RiskItem> updated = riskReviewService.reviewBatch(
                    id, ids, asText(req.get("status")), asText(req.get("reviewer")),
                    asText(req.get("comment")), parseBoolean(req.get("falsePositive")));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("success", true);
            m.put("count", updated.size());
            m.put("review", riskReviewService.summarize(
                    riskItemRepository.findByContractIdOrdered(id)));
            return m;
        } catch (IllegalArgumentException | NoSuchElementException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    /**
     * 结构化审查报告导出（JSON）：台账详情 + 规则集版本 + 风险清单 + 复核进度。
     *
     * <p>与 Word 报告互补：Word 面向客户交付，本接口面向系统集成（OA / 案件管理），
     * 字段稳定，可直接落入第三方系统。</p>
     */
    @GetMapping("/{id}/report")
    public Map<String, Object> structuredReport(@PathVariable Long id) {
        ContractInfo info = repo.findByIdAndTenantId(id, TenantContext.current()).orElse(null);
        if (info == null) {
            return Map.of("success", false, "message", "审查记录不存在: " + id);
        }
        List<RiskItem> risks = riskItemRepository.findByContractIdOrdered(id);
        Map<String, Object> tokens = new LinkedHashMap<>();
        tokens.put("prompt", info.getPromptTokens());
        tokens.put("completion", info.getCompletionTokens());
        tokens.put("total", info.getTotalTokens());

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", true);
        m.put("contractId", id);
        m.put("filePath", info.getFilePath());
        m.put("reportFileName", info.getReportFileName());
        m.put("playbookVersion", info.getPlaybookVersion());
        m.put("reviewTime", info.getReviewTime());
        m.put("tokens", tokens);
        m.put("summary", riskReviewService.summarize(risks));
        m.put("risks", risks);
        return m;
    }

    /**
     * 合同台账分页查询。
     *
     * <p>查询优先级：多条件组合 > 单条件 > 全量。</p>
     * <p>排序支持：传 sortBy=contractAmount / reviewTime，sortDir=asc / desc。</p>
     */
    @GetMapping("/ledger")
    public Map<String, Object> ledger(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String partyA,
            @RequestParam(required = false) String partyB,
            @RequestParam(required = false) String jurisdiction,
            @RequestParam(required = false) String penaltyRate,
            @RequestParam(required = false) BigDecimal minAmount,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime startTime,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime endTime,
            @RequestParam(defaultValue = "reviewTime") String sortBy,
            @RequestParam(defaultValue = "desc") String sortDir) {

        // 1. 参数兜底
        int safePage = Math.max(0, page - 1);
        int safeSize = Math.min(Math.max(1, size), 100);
        Sort.Direction dir = "asc".equalsIgnoreCase(sortDir) ? Sort.Direction.ASC : Sort.Direction.DESC;
        // 只允许几个白名单字段，防止前端传非法字段导致 SQL 报错
        String safeSortBy = switch (sortBy) {
            case "contractAmount", "reviewTime", "id" -> sortBy;
            default -> "reviewTime";
        };
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(dir, safeSortBy));

        // 2. 统一走租户隔离的组合查询
        Page<ContractInfo> p = repo.searchLedger(
                TenantContext.current(),
                blankToNull(partyA), blankToNull(partyB),
                blankToNull(jurisdiction), blankToNull(penaltyRate),
                minAmount, startTime, endTime, pageable);

        // 3. 组装返回
        Map<String, Object> result = new HashMap<>();
        result.put("total", p.getTotalElements());
        result.put("page", page);
        result.put("size", safeSize);
        result.put("totalPages", p.getTotalPages());
        result.put("sortBy", safeSortBy);
        result.put("sortDir", dir.name());
        result.put("list", p.getContent());
        return result;
    }

    @GetMapping("/ledger/{id}")
    public Object detail(@PathVariable Long id) {
        return repo.findByIdAndTenantId(id, TenantContext.current()).orElse(null);
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime monthStart = now.withDayOfMonth(1).withHour(0).withMinute(0).withSecond(0);
        String tenant = TenantContext.current();

        long total = repo.countByTenantId(tenant);
        long thisMonth = repo.countByTenantIdAndReviewTimeBetween(tenant, monthStart, now);
        BigDecimal monthAmount = repo
                .sumContractAmountByTenantIdAndReviewTimeBetween(tenant, monthStart, now);

        // ★ 新增 token 统计
        Long monthTokens = repo.sumTotalTokensByTenantIdAndReviewTimeBetween(tenant, monthStart, now);
        List<Object[]> promptCompletion = repo
                .sumPromptAndCompletionTokensByTenantId(tenant, monthStart, now);
        long monthPrompt = 0L;
        long monthCompletion = 0L;

        if (promptCompletion != null && !promptCompletion.isEmpty()) {
            Object[] row = promptCompletion.get(0);
            if (row != null && row.length >= 2) {
                monthPrompt = (row[0] != null) ? ((Number) row[0]).longValue() : 0L;
                monthCompletion = (row[1] != null) ? ((Number) row[1]).longValue() : 0L;
            }
        }

        Map<String, Object> m = new HashMap<>();
        m.put("totalContracts", total);
        m.put("monthContracts", thisMonth);
        m.put("monthAmount", monthAmount == null ? BigDecimal.ZERO : monthAmount);
        m.put("monthTotalTokens", monthTokens == null ? 0L : monthTokens);
        m.put("monthPromptTokens", monthPrompt);
        m.put("monthCompletionTokens", monthCompletion);
        return m;
    }

    /**
     * 新增：token 消耗明细（按合同类型或客户维度汇总）。
     */
    @GetMapping("/stats/tokens")
    public Map<String, Object> tokenStats(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime endTime) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime start = startTime != null ? startTime : now.withDayOfMonth(1).withHour(0).withMinute(0).withSecond(0);
        LocalDateTime end = endTime != null ? endTime : now;

        List<Object[]> byParty = repo.sumTokensByPartyAByTenantId(TenantContext.current(), start, end);
        List<Map<String, Object>> partyList = byParty.stream().map(row -> {
            Map<String, Object> item = new HashMap<>();
            item.put("partyA", row[0]);
            item.put("totalTokens", row[1] == null ? 0L : ((Number) row[1]).longValue());
            return item;
        }).toList();

        return Map.of(
                "startTime", start,
                "endTime", end,
                "byPartyA", partyList
        );
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }

    /** 解析批量复核的 riskIds：容忍数字/字符串混传，非法值直接报错。 */
    private static List<Long> parseRiskIds(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalArgumentException("riskIds 不能为空");
        }
        List<Long> ids = new ArrayList<>(list.size());
        for (Object o : list) {
            if (o == null) {
                continue;
            }
            String s = String.valueOf(o).trim();
            if (s.isEmpty()) {
                continue;
            }
            try {
                ids.add(Long.parseLong(s));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("riskIds 含非法值: " + s);
            }
        }
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("riskIds 不能为空");
        }
        return ids;
    }

    private static String asText(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /** 容忍 true/false、1/0、字符串混传；无法识别时按 false 处理。 */
    private static Boolean parseBoolean(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Boolean b) {
            return b;
        }
        String s = String.valueOf(o).trim();
        if (s.isEmpty()) {
            return null;
        }
        return "true".equalsIgnoreCase(s) || "1".equals(s);
    }
}