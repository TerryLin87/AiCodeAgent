package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.service.law.LawRetrievalService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/law")
public class LawSearchController {

    @Autowired
    private LawRetrievalService lawRetrievalService;

    /**
     * 法条检索。
     * body: { "query": "劳动合同双倍工资", "topK": 20, "minScore": 0.3 }
     */
    @PostMapping("/search")
    public Map<String, Object> search(@RequestBody Map<String, Object> body) {
        String query = (String) body.get("query");
        int topK = body.get("topK") != null ? ((Number) body.get("topK")).intValue() : 20;
        double minScore = body.get("minScore") != null ? ((Number) body.get("minScore")).doubleValue() : 0.3;

        if (query == null || query.isBlank()) {
            return Map.of("total", 0, "list", List.of());
        }

        List<RetrievedClause> clauses = lawRetrievalService.searchClauses(query, topK, minScore);
        List<Map<String, Object>> list = clauses.stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("lawName", c.getLawName());
            m.put("articleNo", c.getArticleNo());
            m.put("chapter", c.getChapter());
            m.put("content", c.getContent());
            m.put("validityStatus", c.getValidityStatus());
            m.put("effectiveDate", c.getEffectiveDate());
            m.put("documentType", c.getDocumentType());
            m.put("practiceArea", c.getPracticeArea());
            m.put("sourceUrl", c.getSourceUrl());
            m.put("score", Math.round(c.getScore() * 1000) / 1000.0);
            return m;
        }).toList();

        return Map.of("total", list.size(), "list", list);
    }
}