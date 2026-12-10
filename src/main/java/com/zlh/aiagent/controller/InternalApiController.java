package com.zlh.aiagent.controller;

import com.zlh.aiagent.data.entity.law.PlaybookRule;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.jpa.law.PlaybookRuleRepository;
import com.zlh.aiagent.service.law.LawRetrievalService;
import com.zlh.aiagent.service.common.CitationStore;
import com.zlh.aiagent.utils.LogSanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/internal/api")
public class InternalApiController {

    @Autowired
    private LawRetrievalService lawRetrievalService;

    @Autowired
    private CitationStore citationStore;

    @Autowired
    private PlaybookRuleRepository playbookRuleRepository;

    private static final List<String> NOISE_WORDS = List.of(
            "什么时候生效", "什么时候", "生效日期", "施行日期", "生效时间", "施行时间",
            "何时", "生效", "施行", "日期", "时间");

    @PostMapping("/search-laws")
    public List<Map<String, Object>> searchLaws(@RequestBody Map<String, String> body) {
        String query = body.get("query");
        if (query == null || query.isBlank()) return List.of();

        List<RetrievedClause> clauses = lawRetrievalService.searchClauses(query, 8, 0.3);

        // 长尾词剥离重试
        if (clauses.isEmpty()) {
            String cleaned = sanitizeQuery(query);
            if (!cleaned.isEmpty() && !cleaned.equals(query)) {
                clauses = lawRetrievalService.searchClauses(cleaned, 8, 0.3);
            }
        }

        List<Map<String, Object>> result = new ArrayList<>();
        List<String> refIds = new ArrayList<>();
        for (RetrievedClause c : clauses) {
            // ★ 关键：写入引用缓存。本接口跑在 Tomcat 线程，没有会话 ThreadLocal，
            // 只能写全区桶（sessionId=null）；主流程读取时会本会话桶 miss 后回退全局桶。
            citationStore.register(null, c.getSourceId(), c);
            refIds.add(c.getSourceId());

            Map<String, Object> map = new HashMap<>();
            map.put("refId", c.getSourceId());
            map.put("lawName", c.getLawName());
            map.put("articleNo", c.getArticleNo());
            map.put("content", c.getContent());
            map.put("validityStatus", c.getValidityStatus());
            map.put("effectiveDate", c.getEffectiveDate());
            map.put("sourceUrl", c.getSourceUrl());
            result.add(map);
        }
        // MCP 回调检索日志：入参、命中数、引用 id，与主链路「检索·聚合/引用·登记」对账
        log.info("[internal] search-laws query={}, hits={}, refIds={}",
                LogSanitizer.mask(query), clauses.size(), refIds);
        return result;
    }

    @PostMapping("/get-playbook")
    public List<Map<String, Object>> getPlaybook(@RequestBody Map<String, String> body) {
        String contractType = body.getOrDefault("contractType", "采购合同");
        List<PlaybookRule> rules = playbookRuleRepository.findByContractType(contractType);
        if (rules.isEmpty()) {
            rules = playbookRuleRepository.findByContractType("采购合同"); // 兜底
        }
        log.info("[internal] get-playbook contractType={}, rules={}", contractType, rules.size());
        return rules.stream().map(r -> {
            Map<String, Object> map = new HashMap<>();
            map.put("clauseType", r.getClauseType());
            map.put("standardText", r.getStandardText());
            map.put("riskWarning", r.getRiskWarning());
            map.put("riskLevel", r.getRiskLevel());
            return map;
        }).toList();
    }

    private String sanitizeQuery(String query) {
        String q = query;
        for (String w : NOISE_WORDS) q = q.replace(w, " ");
        return q.replaceAll("\\s+", " ").trim();
    }
}