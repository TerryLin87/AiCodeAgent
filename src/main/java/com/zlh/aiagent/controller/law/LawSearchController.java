package com.zlh.aiagent.controller.law;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zlh.aiagent.data.common.RetrievalResult;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.service.law.LawRetrievalService;
import com.zlh.aiagent.service.common.CitationStore;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.service.vector.request.QueryReq;
import io.milvus.v2.service.vector.response.QueryResp;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@Slf4j
@RestController
@RequestMapping("/api/law")
public class LawSearchController {

    @Autowired
    private LawRetrievalService lawRetrievalService;

    /**
     * 引用缓存（sourceId -> RetrievalResult）持有者，与 InternalApiController#searchLaws
     * 写入的是同一张全局表。用 sourceId 反查可拿到当初命中的原始法名/条号，
     * 比前端从正文正则抠出的更精确（解决“简称 vs 全称”对不上）。
     */
    @Autowired
    private CitationStore citationStore;

    @Autowired
    private MilvusClientV2 milvusClient;

    /**
     * 集合名：必须与生产检索链路（lawCaseEmbeddingStore）一致。
     *
     * <p>旧代码写死 "law_contract_kb"，而检索用的是 {@code zlh.milvus.collection}
     * （默认 law_case_kb），两者不是同一个集合，导致详情页永远查不到数据。</p>
     */
    @Value("${zlh.milvus.collection:law_case_kb}")
    private String collectionName;

    /**
     * LangChain4j 的 Milvus store 把元数据整体写进一个 JSON 字段（metadataFieldName，默认 "metadata"），
     * 正文写在 text 字段。因此：
     * <ul>
     *   <li>过滤必须走 JSON 路径：{@code metadata["lawName"] == "..."}，而不是顶层 {@code lawName == "..."}；</li>
     *   <li>出参只能取 {@code text} + {@code metadata} 两个真实列，再在应用层解析 JSON。</li>
     * </ul>
     */
    private static final String METADATA_FIELD = "metadata";
    private static final String TEXT_FIELD = "text";

    private static final ObjectMapper MAPPER = new ObjectMapper();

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
     * <p><b>lawName 与 sourceId 二者至少给一个。</b>优先传 sourceId：前端从「法律依据」正文
     * 正则抠出的法名常是简称（如“劳动合同法”），与 Milvus 里的《中华人民共和国劳动合同法》
     * 对不上就会查不到；sourceId（即 Citation 的 refId / refIds[0]）能直接从引用缓存
     * 换出当初命中的原始法名与条号。</p>
     *
     * @param lawName   法律名称（精确匹配，如“中华人民共和国劳动合同法”）；可缺省，由 sourceId 反查
     * @param articleNo 可选，目标条号（如“第八十二条”），前端用来滚动定位；缺省时取 sourceId 对应条号
     * @param sourceId  可选，引用 ID，优先级高于 lawName
     */
    @GetMapping("/detail")
    public Map<String, Object> detail(@RequestParam(required = false) String lawName,
                                      @RequestParam(required = false) String articleNo,
                                      @RequestParam(required = false) String sourceId) {

        // 0. sourceId 反查引用缓存：拿到当初检索命中的原始法名/条号。
        //    法名以缓存为准（解决简称/全称不一致）；缓存未命中（如 30 分钟 TTL 已过期）则回退入参。
        boolean resolvedFromCache = false;
        if (sourceId != null && !sourceId.isBlank()) {
            // 详情页是无会话上下文的独立请求，只可查全局桶（sessionId=null）
            RetrievalResult cached = citationStore.find(null, sourceId);
            if (cached != null) {
                String cachedLawName = cached.getMetadata("lawName");
                if (cachedLawName != null && !cachedLawName.isBlank()) {
                    lawName = cachedLawName;
                }
                if (articleNo == null || articleNo.isBlank()) {
                    articleNo = cached.getMetadata("articleNo");
                }
                resolvedFromCache = true;
                log.info("[法条详情] sourceId={} 命中引用缓存: lawName={}, articleNo={}",
                        sourceId, lawName, articleNo);
            } else {
                log.warn("[法条详情] sourceId 未命中引用缓存（可能已过期），回退入参: sourceId={}, lawName={}",
                        sourceId, lawName);
            }
        }

        if (lawName == null || lawName.isBlank()) {
            return Map.of("success", false,
                    "message", "缺少法律名称，且未能通过 sourceId 解析出法条（引用缓存可能已过期）");
        }

        // 1. 主路径：按 LangChain4j 写入的 JSON 字段过滤 metadata["lawName"] == "..."
        boolean metadataMode = true;
        QueryResp resp;
        try {
            resp = queryByMetadataField(lawName);
        } catch (Exception e) {
            log.warn("[法条详情] metadata 路径过滤失败，回退顶层字段: collection={}, msg={}",
                    collectionName, e.getMessage());
            metadataMode = false;
            try {
                resp = queryByFlatColumns(lawName);
            } catch (Exception e2) {
                log.error("[法条详情] Milvus 查询失败: collection={}, lawName={}, msg={}",
                        collectionName, lawName, e2.getMessage());
                return Map.of("success", false,
                        "message", "查询失败[" + collectionName + "]: " + e2.getMessage());
            }
        }

        List<QueryResp.QueryResult> rows = resp == null ? null : resp.getQueryResults();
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
        // 底层条文存在重复入库，详情页按「条号 + 内容」去重，避免同一法条展示两遍
        java.util.Set<String> seenArticles = new java.util.HashSet<>();

        for (QueryResp.QueryResult row : rows) {
            Map<String, Object> entity = row == null ? null : row.getEntity();
            if (entity == null || entity.isEmpty()) {
                continue;
            }
            // metadata 是 JSON 字段，SDK 回传的是 gson JsonObject；兜底模式下则是顶层标量列
            Map<String, Object> meta = metadataMode
                    ? asMap(entity.get(METADATA_FIELD))
                    : flatRow(entity);
            String aNo = str(meta.get("articleNo"));
            String content = metadataMode ? str(entity.get(TEXT_FIELD)) : str(entity.get("content"));
            if (!seenArticles.add(aNo + "|" + (content == null ? "" : content.hashCode()))) {
                continue;
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("articleNo", aNo);
            item.put("chapter", str(meta.get("chapter")));
            item.put("content", content);
            item.put("anchorId", anchorOf(aNo));
            articles.add(item);

            if (validityStatus == null) validityStatus = str(meta.get("validityStatus"));
            if (effectiveDate == null) effectiveDate = str(meta.get("effectiveDate"));
            if (documentType == null) documentType = str(meta.get("documentType"));
            if (practiceArea == null) practiceArea = str(meta.get("practiceArea"));
            String ln = str(meta.get("lawName"));
            if (ln != null && !ln.isBlank()) resolvedLawName = ln;
        }

        if (articles.isEmpty()) {
            return Map.of("success", false, "message", "未找到该法律的条款");
        }

        // 3. 按条号中文数字排序（第八十二条 → 82）
        articles.sort(Comparator.comparingInt(a -> articleNumber((String) a.get("articleNo"))));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("lawName", resolvedLawName);
        result.put("validityStatus", validityStatus);
        result.put("effectiveDate", effectiveDate);
        result.put("documentType", documentType);
        result.put("practiceArea", practiceArea);
        result.put("articles", articles);
        result.put("targetArticleNo", articleNo);
        // 便于排查：法名/条号来自引用缓存（cache）还是入参（param）
        result.put("resolvedFrom", resolvedFromCache ? "cache" : "param");
        return result;
    }

    // ==================== 查询封装 ====================

    /** metadata 是 JSON 字段，用 JSON 路径过滤；出参只取真实存在的 text / metadata 两列 */
    private QueryResp queryByMetadataField(String lawName) {
        QueryReq param = QueryReq.builder()
                .collectionName(collectionName)
                .filter(String.format("%s[\"lawName\"] == \"%s\"", METADATA_FIELD, escape(lawName)))
                .outputFields(List.of(TEXT_FIELD, METADATA_FIELD))
                .limit(2000L)
                .build();
        return milvusClient.query(param);
    }

    /** 兜底：法名是顶层标量列的旧表结构 */
    private QueryResp queryByFlatColumns(String lawName) {
        QueryReq param = QueryReq.builder()
                .collectionName(collectionName)
                .filter(String.format("lawName == \"%s\"", escape(lawName)))
                .outputFields(List.of("lawName", "articleNo", "content", "chapter",
                        "validityStatus", "effectiveDate", "effectiveDateType",
                        "documentType", "practiceArea"))
                .limit(2000L)
                .build();
        return milvusClient.query(param);
    }

    // ==================== 行记录解析 ====================

    /** 把 metadata 列的结果对象统一成 Map：兼容 Map 与 JSON 字符串（gson JsonObject 等） */
    private static Map<String, Object> asMap(Object o) {
        if (o == null) {
            return Map.of();
        }
        if (o instanceof Map<?, ?> mm) {
            Map<String, Object> r = new LinkedHashMap<>();
            mm.forEach((k, v) -> r.put(String.valueOf(k), v));
            return r;
        }
        try {
            return MAPPER.readValue(o.toString(), new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            log.warn("[法条详情] metadata 解析失败: {}", o, e);
            return Map.of();
        }
    }

    /** 兜底模式下，把顶层标量列拼成 Map */
    private static Map<String, Object> flatRow(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : List.of("lawName", "articleNo", "chapter", "validityStatus",
                "effectiveDate", "effectiveDateType", "documentType", "practiceArea")) {
            Object v = row.get(k);
            if (v != null) {
                m.put(k, v);
            }
        }
        return m;
    }

    private static String str(Object v) {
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
