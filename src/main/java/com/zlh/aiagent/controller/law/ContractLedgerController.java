package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.data.entity.law.ContractInfo;
import com.zlh.aiagent.data.entity.law.RiskItem;
import com.zlh.aiagent.jpa.law.ContractInfoRepository;
import com.zlh.aiagent.jpa.law.RiskItemRepository;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/contract")
public class ContractLedgerController {

    @Autowired
    private ContractInfoRepository repo;

    @Autowired
    private RiskItemRepository riskItemRepository;

    /**
     * 某次审查的结构化风险清单（高风险在前）。
     *
     * <p>供台账回看时渲染"风险卡片"并定位合同原文；实时审查时风险列表也会随 result 事件下发。</p>
     */
    @GetMapping("/{id}/risks")
    public Map<String, Object> risks(@PathVariable Long id) {
        List<RiskItem> list = riskItemRepository.findByContractIdOrderByRiskLevelAscIdAsc(id);
        Map<String, Object> m = new HashMap<>();
        m.put("total", list.size());
        m.put("high", list.stream().filter(r -> "HIGH".equals(r.getRiskLevel())).count());
        m.put("medium", list.stream().filter(r -> "MEDIUM".equals(r.getRiskLevel())).count());
        m.put("low", list.stream().filter(r -> "LOW".equals(r.getRiskLevel())).count());
        m.put("list", list);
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

        // 2. 选查询方法
        Page<ContractInfo> p;
        boolean hasAmountOrTime = (minAmount != null || startTime != null || endTime != null);
        if (hasAmountOrTime) {
            // 多条件组合（partyA / partyB 可以为 null）
            p = repo.searchContractsPaged(
                    blankToNull(partyA), blankToNull(partyB),
                    minAmount, startTime, endTime, pageable);
        } else if (partyA != null && !partyA.isBlank()) {
            p = repo.findByPartyAContaining(partyA, pageable);
        } else if (partyB != null && !partyB.isBlank()) {
            p = repo.findByPartyBContaining(partyB, pageable);
        } else if (jurisdiction != null && !jurisdiction.isBlank()) {
            p = repo.findByJurisdictionContaining(jurisdiction, pageable);
        } else if (penaltyRate != null && !penaltyRate.isBlank()) {
            p = repo.findByPenaltyRateContaining(penaltyRate, pageable);
        } else {
            p = repo.findAll(pageable);
        }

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
        return repo.findById(id).orElse(null);
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime monthStart = now.withDayOfMonth(1).withHour(0).withMinute(0).withSecond(0);

        long total = repo.count();
        long thisMonth = repo.countByReviewTimeBetween(monthStart, now);
        BigDecimal monthAmount = repo.sumContractAmountByReviewTimeBetween(monthStart, now);

        // ★ 新增 token 统计
        Long monthTokens = repo.sumTotalTokensByReviewTimeBetween(monthStart, now);
        Object[] promptCompletion = repo.sumPromptAndCompletionTokens(monthStart, now);
        Long monthPrompt = (promptCompletion != null && promptCompletion.length > 0 && promptCompletion[0] != null)
                ? ((Number) promptCompletion[0]).longValue() : 0L;
        Long monthCompletion = (promptCompletion != null && promptCompletion.length > 1 && promptCompletion[1] != null)
                ? ((Number) promptCompletion[1]).longValue() : 0L;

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

        List<Object[]> byParty = repo.sumTokensByPartyA(start, end);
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
}