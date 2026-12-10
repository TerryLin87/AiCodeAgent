package com.zlh.aiagent.controller;

import com.zlh.aiagent.data.entity.AgentRun;
import com.zlh.aiagent.jpa.AgentRunRepository;
import com.zlh.aiagent.utils.TenantContext;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 运行记录查询（ADMIN，按租户隔离）。
 */
@RestController
@RequestMapping("/api/admin/agent-runs")
public class AgentRunController {

    private final AgentRunRepository repository;

    public AgentRunController(AgentRunRepository repository) {
        this.repository = repository;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        int safePage = Math.max(0, page - 1);
        int safeSize = Math.min(Math.max(1, size), 100);
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "id"));
        Page<AgentRun> p = repository.findByTenantId(TenantContext.current(), pageable);

        List<Map<String, Object>> list = p.getContent().stream().map(r -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("runId", r.getRunId());
            item.put("sessionId", r.getSessionId());
            item.put("userId", r.getUserId());
            item.put("domain", r.getDomain());
            item.put("route", r.getRoute());
            item.put("question", r.getQuestion());
            item.put("toolCalls", r.getToolCalls());
            item.put("durationMs", r.getDurationMs());
            item.put("status", r.getStatus());
            item.put("budgetExhausted", r.getBudgetExhausted());
            item.put("traceId", r.getTraceId());
            item.put("createdAt", r.getCreatedAt());
            return item;
        }).toList();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", p.getTotalElements());
        result.put("page", page);
        result.put("size", safeSize);
        result.put("list", list);
        return result;
    }
}
