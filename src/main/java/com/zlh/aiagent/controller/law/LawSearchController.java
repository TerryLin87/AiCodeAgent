package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.service.law.LawRetrievalService;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.QueryResults;
import io.milvus.param.R;
import io.milvus.param.dml.QueryParam;
import io.milvus.response.QueryResultsWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@Slf4j
@RestController
@RequestMapping("/api/law")
public class LawSearchController {

    @Autowired
    private LawRetrievalService lawRetrievalService;

    @Autowired
    private MilvusServiceClient milvusClient;

    private static final String COLLECTION = "law_contract_kb";

    /** 中文数字 → 阿拉伯数字，用于按条号排序 */
    private static final Map<Character, Integer> CN_NUM = Map.of(
            '零', 0, '一', 1, '二', 2, '三', 3, '四', 4,
            '五', 5, '六', 6, '七', 7, '八', 8, '九', 9
    );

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

    /**
     * 查法律全文 + 按条号排序的条款列表。
     *
     * @param lawName   法律名称（精确匹配，如“中华人民共和国劳动合同法”）
     * @param articleNo 可选，目标条号（如“第八十二条”），前端用来滚动定位
     */
    @GetMapping("/detail")
    public Map<String, Object> detail(@RequestParam String lawName,
                                      @RequestParam(required = false) String articleNo) {
        // 1. 从 Milvus 按 lawName 精确过滤，拿所有条款
        QueryParam param = QueryParam.newBuilder()
                .withCollectionName(COLLECTION)
                .withExpr(String.format("lawName == \"%s\"", escape(lawName)))
                .withOutFields(List.of("lawName", "articleNo", "content", "chapter",
                        "validityStatus", "effectiveDate", "effectiveDateType",
                        "documentType", "practiceArea"))
                .withLimit(2000L)
                .build();

        R<QueryResults> result = milvusClient.query(param);
        if (result.getStatus() != 0) {
            log.error("Milvus 查询失败: {}", result.getMessage());
            return Map.of("success", false, "message", "查询失败: " + result.getMessage());
        }

        QueryResultsWrapper wrapper = new QueryResultsWrapper(result.getData());
        List<QueryResultsWrapper.RowRecord> rows = wrapper.getRowRecords();

        if (rows == null || rows.isEmpty()) {
            return Map.of("success", false, "message", "未找到该法律的条款");
        }

        // 2. 组装条款列表，顺便抽取元信息
        List<Map<String, Object>> articles = new ArrayList<>();
        String validityStatus = null;
        String effectiveDate = null;
        String documentType = null;
        String practiceArea = null;
        String resolvedLawName = lawName;

        for (QueryResultsWrapper.RowRecord row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            String aNo = getString(row, "articleNo");
            String content = getString(row, "content");
            String chapter = getString(row, "chapter");

            item.put("articleNo", aNo);
            item.put("chapter", chapter);
            item.put("content", content);
            item.put("anchorId", anchorOf(aNo));
            articles.add(item);

            if (validityStatus == null) validityStatus = getString(row, "validityStatus");
            if (effectiveDate == null) effectiveDate = getString(row, "effectiveDate");
            if (documentType == null) documentType = getString(row, "documentType");
            if (practiceArea == null) practiceArea = getString(row, "practiceArea");
            String ln = getString(row, "lawName");
            if (ln != null && !ln.isBlank()) resolvedLawName = ln;
        }

        // 3. 按条号中文数字排序（第八十二条 → 82）
        articles.sort(Comparator.comparingInt(a -> articleNumber((String) a.get("articleNo"))));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("lawName", resolvedLawName);
        resp.put("validityStatus", validityStatus);
        resp.put("effectiveDate", effectiveDate);
        resp.put("documentType", documentType);
        resp.put("practiceArea", practiceArea);
        resp.put("articles", articles);
        resp.put("targetArticleNo", articleNo);
        return resp;
    }

    private static String getString(QueryResultsWrapper.RowRecord row, String field) {
        Object v = row.get(field);
        return v == null ? null : v.toString();
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String anchorOf(String articleNo) {
        return articleNo == null ? "art-unknown" : "art-" + articleNumber(articleNo);
    }

    /** 从“第八十二条”提取 82；解析失败返回 0（排到前面） */
    private static int articleNumber(String articleNo) {
        if (articleNo == null) return 0;
        String s = articleNo.replace("第", "").replace("条", "").trim();
        int total = 0;
        int current = 0;
        boolean lastWasDigit = false;
        for (char c : s.toCharArray()) {
            if (c >= '0' && c <= '9') {
                current = current * 10 + (c - '0');
                lastWasDigit = true;
            } else if (CN_NUM.containsKey(c)) {
                current = CN_NUM.get(c);
                lastWasDigit = true;
            } else if (c == '十') {
                if (!lastWasDigit) current = 1;
                total += current * 10;
                current = 0;
                lastWasDigit = false;
            } else if (c == '百') {
                if (!lastWasDigit) current = 1;
                total += current * 100;
                current = 0;
                lastWasDigit = false;
            } else if (c == '千') {
                if (!lastWasDigit) current = 1;
                total += current * 1000;
                current = 0;
                lastWasDigit = false;
            }
        }
        return total + current;
    }
}