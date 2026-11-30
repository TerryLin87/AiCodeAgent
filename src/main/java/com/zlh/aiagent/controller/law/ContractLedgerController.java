package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.data.entity.law.ContractInfo;
import com.zlh.aiagent.jpa.law.ContractInfoRepository;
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
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/contract")
public class ContractLedgerController {

    @Autowired
    private ContractInfoRepository repo;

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

        Map<String, Object> m = new HashMap<>();
        m.put("totalContracts", total);
        m.put("monthContracts", thisMonth);
        m.put("monthAmount", monthAmount == null ? BigDecimal.ZERO : monthAmount);
        return m;
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }
}