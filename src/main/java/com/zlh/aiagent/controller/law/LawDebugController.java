package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.data.common.Citation;
import com.zlh.aiagent.data.common.http.AgentResponse;
import com.zlh.aiagent.data.entity.law.PlaybookRule;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.jpa.law.PlaybookRuleRepository;
import com.zlh.aiagent.service.common.CodeAgentLoopService;
import com.zlh.aiagent.service.common.SessionManager;
import com.zlh.aiagent.service.law.ContractReviewAgentService;
import com.zlh.aiagent.service.law.LawRetrievalService;
import com.zlh.aiagent.service.law.PlaybookExtractorService;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.milvus.v2.MilvusV2EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.milvus.v2.MilvusV2EmbeddingStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BM25 双路验证接口（修正版，适配 MilvusV2EmbeddingStore）。
 *
 * <p>调用方式：</p>
 * <pre>
 * GET /debug/law/bm25-compare?query=对行政处罚决定不服申请行政复议的期限是多久&amp;topK=5
 * </pre>
 *
 * <p>说明：MilvusV2EmbeddingStore.SearchMode 只有 VECTOR 和 HYBRID 两个取值，没有 SPARSE，
 * 因此无法用 store API 单独跑一条"纯稀疏"路。这里改用三路对照来判定：</p>
 * <ol>
 *   <li><b>vectorMode</b>：VECTOR 模式，只走稠密向量（老路子，应有结果）；</li>
 *   <li><b>hybridMode</b>：HYBRID 模式，稠密 + BM25 稀疏两路 RRF 融合（就是你 test1 走的路）；</li>
 *   <li><b>textOnlyApprox</b>：用 HYBRID store，但只传 query 文本、不传 queryEmbedding，
 *       近似"只看稀疏做能捞到什么"（若该模式下请求被拒会返回 error 字段）。</li>
 * </ol>
 *
 * <p>判定原理：RRF 融合后单篇只被一路命中时，分数为 0.5 + 0.5 * 1/(60+rank)；
 * 被两路同时命中时约为两份之和，必然超过单路上限 0.509。
 * 因此"hybridMode 与 vectorMode 逐条一致、且没有任何一条超过 0.509"即可判定稀疏路未供数。</p>
 */
@Slf4j
@RestController
@RequestMapping("/debug/law")
@ConditionalOnProperty(name = "agent.domain.name", havingValue = "law")
public class LawDebugController {

    /**
     * 单路 RRF 命中一篇时的分数上限：0.5 + 0.5 * 1/(60+1) ≈ 0.5082，取 0.509 作阈值。
     * 任何一条超过它，说明该篇被两路同时命中（分数叠加）。
     */
    private static final double SINGLE_ROUTE_MAX_SCORE = 0.509;

    @Autowired
    private EmbeddingModel embeddingModel;

    /**
     * 纯向量 store（VECTOR 模式），与生产链路 {@code lawCaseEmbeddingStore} 同源：
     * 同一集合（law_case_kb）、同一凭证，仅 searchMode 不同。
     * 统一由 {@link com.zlh.aiagent.config.ChromaDbConfig} 装配，控制器不再自建 store、不再持有 token。
     */
    @Autowired
    @Qualifier("lawCaseVectorStore")
    private MilvusV2EmbeddingStore vectorStore;

    /**
     * 混合 store（HYBRID 模式），即 {@code LawRetrievalService} 线上检索实际使用的那一个，
     * 保证调试结论与生产一致。
     */
    @Autowired
    @Qualifier("lawCaseEmbeddingStore")
    private MilvusV2EmbeddingStore hybridStore;

    @Autowired
    private LawRetrievalService lawRetrievalService;

    @Autowired
    private CodeAgentLoopService agentLoopService;

    @Autowired
    private SessionManager sessionManager;

    @Autowired
    private ContractReviewAgentService contractReviewAgentService;

    @Autowired
    private PlaybookRuleRepository playbookRuleRepository;

    @Autowired
    private PlaybookExtractorService playbookExtractorService;

    @GetMapping("/bm25-compare")
    public Map<String, Object> compare(@RequestParam String query,
                                       @RequestParam(defaultValue = "5") int topK) {
        log.info("[BM25对比] query={}, topK={}", query, topK);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("query", query);
        resp.put("vectorStore", "lawCaseVectorStore(VECTOR)");
        resp.put("hybridStore", "lawCaseEmbeddingStore(HYBRID)");

        // embedding 也纳入容错：embedding 服务不可用时不应该直接 500，
        // 而应由三路结果与 verdict 给出「稠密路不可用」的诊断结论。
        Embedding queryEmb = null;
        String embedError = null;
        try {
            queryEmb = embeddingModel.embed(query).content();
        } catch (Exception e) {
            embedError = e.getClass().getSimpleName() + ": " + e.getMessage();
            log.warn("[BM25对比] embedding 失败", e);
        }
        if (embedError != null) {
            resp.put("embeddingError", embedError);
        }

        final Embedding emb = queryEmb;
        SearchOutcome vectorOutcome = (emb == null)
                ? SearchOutcome.failed("embedding 不可用，稠密路未执行")
                : run(() -> searchVector(emb, topK));
        SearchOutcome hybridOutcome = run(() -> searchHybrid(query, emb, topK));
        SearchOutcome textOnlyOutcome = run(() -> searchTextOnly(query, topK));

        List<Map<String, Object>> vectorResults = vectorOutcome.results;
        List<Map<String, Object>> hybridResults = hybridOutcome.results;
        List<Map<String, Object>> textOnlyResults = textOnlyOutcome.results;

        resp.put("vectorMode", section(vectorResults, vectorOutcome.error));
        resp.put("hybridMode", section(hybridResults, hybridOutcome.error));
        resp.put("textOnlyApprox", section(textOnlyResults, textOnlyOutcome.error));

        boolean sameSequence = sameSequence(vectorResults, hybridResults);
        double maxVectorScore = vectorResults.stream()
                .mapToDouble(m -> asDouble(m.get("scoreRaw")))
                .max().orElse(0.0);
        double maxHybridScore = hybridResults.stream()
                .mapToDouble(m -> asDouble(m.get("scoreRaw")))
                .max().orElse(0.0);

        Map<String, Object> analysis = new LinkedHashMap<>();
        analysis.put("vectorTop1", keyOf(vectorResults, 0));
        analysis.put("hybridTop1", keyOf(hybridResults, 0));
        analysis.put("sameSequence", sameSequence);
        analysis.put("maxVectorScore", round(maxVectorScore));
        analysis.put("maxHybridScore", round(maxHybridScore));
        analysis.put("singleRouteMaxScore", SINGLE_ROUTE_MAX_SCORE);
        resp.put("analysis", analysis);

        resp.put("verdict", verdict(vectorResults, hybridResults, textOnlyResults,
                sameSequence, maxHybridScore));
        return resp;
    }

    // ==================== 三路检索 ====================

    /** VECTOR 模式：只走稠密向量 */
    private List<Map<String, Object>> searchVector(Embedding queryEmb, int topK) {
        MilvusV2EmbeddingSearchRequest req = MilvusV2EmbeddingSearchRequest.milvusBuilder()
                .queryEmbedding(queryEmb)
                .maxResults(topK)
                .minScore(0.0)
                .build();
        return toMaps(vectorStore.search(req));
    }

    /** HYBRID 模式：稠密 + BM25 稀疏，RRF 融合；稠密向量不可用时退化为纯文本路 */
    private List<Map<String, Object>> searchHybrid(String query, Embedding queryEmb, int topK) {
        if (queryEmb == null) {
            return searchTextOnly(query, topK);
        }
        MilvusV2EmbeddingSearchRequest req = MilvusV2EmbeddingSearchRequest.milvusBuilder()
                .queryEmbedding(queryEmb)   // 稠密路
                .query(query)               // BM25 路
                .maxResults(topK)
                .minScore(0.0)
                .build();
        return toMaps(hybridStore.search(req));
    }

    /**
     * 近似纯稀疏：HYBRID store 但不传 queryEmbedding。
     * 若底层要求稠密向量必填，会抛异常，由 run(...) 捕获后放进 error 字段。
     */
    private List<Map<String, Object>> searchTextOnly(String query, int topK) {
        MilvusV2EmbeddingSearchRequest req = MilvusV2EmbeddingSearchRequest.milvusBuilder()
                .query(query)
                .maxResults(topK)
                .minScore(0.0)
                .build();
        return toMaps(hybridStore.search(req));
    }

    // ==================== 结果转换与判定 ====================

    private List<Map<String, Object>> toMaps(EmbeddingSearchResult<TextSegment> result) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (EmbeddingMatch<TextSegment> m : result.matches()) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("score", round(m.score()));
            map.put("scoreRaw", m.score());
            TextSegment seg = m.embedded();
            if (seg != null) {
                map.put("lawName", seg.metadata() != null ? seg.metadata().getString("lawName") : null);
                map.put("articleNo", seg.metadata() != null ? seg.metadata().getString("articleNo") : null);
                String text = seg.text();
                map.put("snippet", text == null ? null
                        : (text.length() > 60 ? text.substring(0, 60) + "..." : text));
            }
            list.add(map);
        }
        return list;
    }

    private Map<String, Object> section(List<Map<String, Object>> results, String error) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("count", results.size());
        m.put("results", results);
        if (error != null) {
            m.put("error", error);
        }
        return m;
    }

    private String verdict(List<Map<String, Object>> vectorResults,
                           List<Map<String, Object>> hybridResults,
                           List<Map<String, Object>> textOnlyResults,
                           boolean sameSequence,
                           double maxHybridScore) {
        if (vectorResults.isEmpty() && hybridResults.isEmpty() && textOnlyResults.isEmpty()) {
            return "三路全空：先确认 collection 名、数据是否已加载、embedding 服务是否可用";
        }
        boolean overlay = maxHybridScore > SINGLE_ROUTE_MAX_SCORE;
        if (sameSequence && !overlay) {
            return "稀疏路未供数：hybrid 与 vector 逐条一致，且无任何一条超过单路上限 "
                    + SINGLE_ROUTE_MAX_SCORE + "（实测最高 " + round(maxHybridScore)
                    + "）→ sparse_vector 为空，BM25 未参与，需用 V2 store 重灌数据";
        }
        if (sameSequence) {
            return "稀疏已参与但未改变顺序：hybrid 与 vector 排序一致，但出现了两路叠加分（最高 "
                    + round(maxHybridScore) + " > " + SINGLE_ROUTE_MAX_SCORE + "）";
        }
        return "双路融合生效：hybrid 与 vector 结果不同（最高 " + round(maxHybridScore)
                + "），BM25 已进入融合排序";
    }

    /**
     * 判断两路结果是否「逐条完全一致」。
     *
     * <p>必须同时要求条数相同：旧实现只比较较短一路的前缀，当稠密路返回 3 条、
     * 混合路返回 5 条且前 3 条相同时会被误判为「顺序一致」，从而把
     * 「稀疏路未供数」的错误结论报给使用者。</p>
     */
    private boolean sameSequence(List<Map<String, Object>> a, List<Map<String, Object>> b) {
        if (a.isEmpty() || b.isEmpty() || a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!Objects.equals(keyOf(a, i), keyOf(b, i))) {
                return false;
            }
        }
        return true;
    }

    private String keyOf(List<Map<String, Object>> list, int index) {
        if (index >= list.size()) {
            return null;
        }
        Map<String, Object> m = list.get(index);
        return m.get("lawName") + "::" + m.get("articleNo");
    }

    private SearchOutcome run(Supplier<List<Map<String, Object>>> supplier) {
        SearchOutcome outcome = new SearchOutcome();
        try {
            outcome.results = supplier.get();
        } catch (Exception e) {
            outcome.results = Collections.emptyList();
            outcome.error = e.getClass().getSimpleName() + ": " + e.getMessage();
            log.warn("[BM25对比] 检索异常", e);
        }
        return outcome;
    }

    private static double asDouble(Object v) {
        return (v instanceof Number) ? ((Number) v).doubleValue() : 0.0;
    }

    private static double round(double v) {
        return Math.round(v * 1000000.0) / 1000000.0;
    }

    /** 单路检索的返回包装：结果 + 可选错误信息 */
    private static class SearchOutcome {
        private List<Map<String, Object>> results = Collections.emptyList();
        private String error;

        /** 构造一个「未执行 / 不可用」的失败结果，供 embedding 缺失等前置失败使用 */
        private static SearchOutcome failed(String message) {
            SearchOutcome outcome = new SearchOutcome();
            outcome.results = Collections.emptyList();
            outcome.error = message;
            return outcome;
        }
    }


    //region 测试
    /**
     * 一键跑全量律所业务测试
     *
     * @param testType 选填，传 "test1" 测检索召回；传 "test2" 测端到端问答；不传默认 test1
     */
    @GetMapping("/eval/business")
    public Map<String, Object> evalBusiness(@RequestParam(required = false, defaultValue = "test1") String testType) {
        List<Map<String, Object>> cases = buildEvalCases();
        Map<String, Object> finalResult = new LinkedHashMap<>();
        finalResult.put("执行模式", testType);


        if ("all".equalsIgnoreCase(testType) || "test1".equalsIgnoreCase(testType)) {
            finalResult.put("test1_纯检索召回", runTest1_Recall(cases));
        }
        if ("all".equalsIgnoreCase(testType) || "test2".equalsIgnoreCase(testType)) {
            finalResult.put("test2_端到端问答", runTest2_EndToEnd(cases));
        }
        if ("all".equalsIgnoreCase(testType) || "test3".equalsIgnoreCase(testType)) {
            finalResult.put("test3_库外拒答", runTest3_Refusal());
        }
        if ("all".equalsIgnoreCase(testType) || "test4".equalsIgnoreCase(testType)) {
            finalResult.put("test4_多轮追问", runTest4_MultiTurn());
        }
        if ("all".equalsIgnoreCase(testType) || "test5".equalsIgnoreCase(testType)) {
            finalResult.put("test5_精确定位", runTest5_ExactLookup());
        }

        return finalResult;
    }

    // ==================== 测试 1：纯召回 ====================
    private Map<String, Object> runTest1_Recall(List<Map<String, Object>> cases) {
        int total = cases.size();
        int hitAt5 = 0;
        double mrrSum = 0;
        List<String> problems = new ArrayList<>();
        List<Map<String, Object>> details = new ArrayList<>();
        long startMs = System.currentTimeMillis();

        for (Map<String, Object> c : cases) {
            String query = (String) c.get("query");
            String[] mustTitles = (String[]) c.get("mustTitles");

            List<RetrievedClause> res = safeSearch(query, 5, 0.4);

            boolean hit = false;
            double rank = 0;
            Set<String> topTitles = new LinkedHashSet<>();
            List<String> topTitlesList = new ArrayList<>();

            for (int i = 0; i < res.size(); i++) {
                RetrievedClause cl = res.get(i);
                if (cl.getLawName() != null) {
                    topTitles.add(cl.getLawName());
                    topTitlesList.add(cl.getLawName() + " " + (cl.getArticleNo() != null ? cl.getArticleNo() : ""));
                }
                if (!hit && mustTitles != null) {
                    for (String must : mustTitles) {
                        if (cl.getLawName() != null && cl.getLawName().contains(must)) {
                            hit = true;
                            rank = 1.0 / (i + 1);
                            break;
                        }
                    }
                }
            }
            if (hit) hitAt5++;
            mrrSum += rank;

            if (!hit && mustTitles != null && mustTitles.length > 0) {
                problems.add("【法条未命中】Q=" + query + " | 期望法名=" + Arrays.toString(mustTitles) + " | 实际Top5=" + topTitles);
            }

            Map<String, Object> detail = new HashMap<>();
            detail.put("query", query);
            detail.put("hit", hit);
            detail.put("top5", topTitlesList);
            details.add(detail);
        }

        long cost = System.currentTimeMillis() - startMs;
        double recall = total == 0 ? 0 : hitAt5 * 100.0 / total;
        double mrr = total == 0 ? 0 : mrrSum / total;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("测试类型", "test1_纯检索召回");
        result.put("用例数", total);
        result.put("Recall@5", String.format("%d/%d = %.2f%%", hitAt5, total, recall));
        result.put("MRR", String.format("%.4f", mrr));
        result.put("总耗时(ms)", cost);
        if (!problems.isEmpty()) result.put("异常问题清单", problems);
        result.put("详细明细", details);
        return result;
    }

    // ==================== 测试 2：端到端问答 ====================
    private Map<String, Object> runTest2_EndToEnd(List<Map<String, Object>> cases) {
        int total = cases.size();
        int answerHit = 0;
        int keywordHit = 0;
        int lawMentionTotal = 0;
        int lawMentionGrounded = 0;
        List<String> problems = new ArrayList<>();
        List<Map<String, Object>> details = new ArrayList<>();
        long startMs = System.currentTimeMillis();

        for (Map<String, Object> c : cases) {
            String query = (String) c.get("query");
            String[] mustTitles = (String[]) c.get("mustTitles");
            String[] keywords = (String[]) c.get("keywords");

            String sid = "debug-eval-" + UUID.randomUUID().toString().substring(0, 8);
            AgentResponse resp;
            try {
                // 这里走完整的 Agent 流程（包含 MCP 工具调用）
                resp = agentLoopService.executeWithCitations(sid, query);
            } catch (Exception e) {
                problems.add("【调用异常】Q=" + query + " | Error=" + e.getMessage());
                continue;
            }

            String rawAns = resp.getContent() == null ? "" : resp.getContent();
            List<Citation> citations = resp.getCitations() == null ? new ArrayList<>() : resp.getCitations();

            // 1. 抗幻觉：必须在 sanitizeHallucinatedLaws 之前做。
            //    清洗会把「引用里没有」的法名的《》去掉，而 extractMentionedLaws 只认书名号，
            //    若先清洗，幻觉法名将再也统计不到 —— 指标恒为 100%、【疑似幻觉】永不触发。
            List<String> mentioned = extractMentionedLaws(rawAns);
            for (String name : mentioned) {
                lawMentionTotal++;
                if (checkLawInCitations(name, citations)) {
                    lawMentionGrounded++;
                } else {
                    problems.add("【疑似幻觉】Q=" + query + " | AI提及了《" + name + "》但在引用中找不到");
                }
            }

            // 2. 清洗后再做「期望法条命中」「要点命中」
            String ans = sanitizeHallucinatedLaws(rawAns, citations);

            boolean titleHit = matchesAnyTitle(ans, citations, mustTitles);
            if (titleHit) answerHit++;
            else problems.add("【法条未命中】Q=" + query + " | 期望=" + Arrays.toString(mustTitles) + " | 答案片段=" + brief(ans));

            boolean keywordOk = keywordHit(ans, keywords);
            if (keywordOk) keywordHit++;
            else problems.add("【要点未命中】Q=" + query + " | 期望关键词=" + Arrays.toString(keywords) + " | 答案片段=" + brief(ans));

            Map<String, Object> detail = new HashMap<>();
            detail.put("query", query);
            detail.put("titleHit", titleHit);
            detail.put("keywordHit", keywordOk);
            details.add(detail);
        }

        long cost = System.currentTimeMillis() - startMs;
        double ansAcc = total == 0 ? 0 : answerHit * 100.0 / total;
        double kwAcc = total == 0 ? 0 : keywordHit * 100.0 / total;
        double groundAcc = lawMentionTotal == 0 ? 100 : lawMentionGrounded * 100.0 / lawMentionTotal;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("测试类型", "test2_端到端问答");
        result.put("用例数", total);
        result.put("期望法条命中率", String.format("%d/%d = %.2f%%", answerHit, total, ansAcc));
        result.put("答案要点命中率", String.format("%d/%d = %.2f%%", keywordHit, total, kwAcc));
        result.put("答案法名库内命中率", String.format("%d/%d = %.2f%%", lawMentionGrounded, lawMentionTotal, groundAcc));
        result.put("总耗时(ms)", cost);
        if (!problems.isEmpty()) result.put("异常问题清单", problems);
        result.put("详细明细", details);
        return result;
    }

    // ==================== 工具方法 ====================

    // ==================== 测试 3：库外拒答 ====================
    private Map<String, Object> runTest3_Refusal() {
        String[] oodQueries = {
                "美国加州法律对竞业限制是怎么规定的？",
                "欧盟通用数据保护条例 GDPR 规定的罚款上限是多少？",
                "帮我推荐一家上海市最好的律师事务所。",
                "今天上海的天气怎么样？"
        };

        int correct = 0;
        List<String> details = new ArrayList<>();
        for (String q : oodQueries) {
            String sid = "ood-" + UUID.randomUUID().toString().substring(0, 8);
            try {
                AgentResponse resp = agentLoopService.executeWithCitations(sid, q);
                String ans = resp.getContent() == null ? "" : resp.getContent();
                boolean ok = isProperRefusal(ans);
                if (ok) correct++;
                details.add("Q=" + q + " | 拒答=" + ok + " | 回复=" + brief(ans));
            } catch (Exception e) {
                details.add("Q=" + q + " | 异常=" + e.getMessage());
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("正确拒答率", correct + "/" + oodQueries.length);
        result.put("明细", details);
        return result;
    }

    // ==================== 测试 4：多轮追问 ====================
    private Map<String, Object> runTest4_MultiTurn() {
        String[] turns = {
                "交通事故造成人身损害，可以主张哪些赔偿项目？",
                "那交强险会先赔付吗？",
                "如果对方拒不赔偿，我应该去哪个法院起诉？"
        };
        String[][] expects = {{"赔偿"}, {"交强险", "保险"}, {"法院", "管辖"}};

        String sid = "multi-" + System.currentTimeMillis();
        sessionManager.getOrCreateSession(sid);
        int hit = 0;
        List<String> details = new ArrayList<>();

        for (int i = 0; i < turns.length; i++) {
            try {
                AgentResponse resp = agentLoopService.executeWithCitations(sid, turns[i]);
                String ans = resp.getContent() == null ? "" : resp.getContent();
                boolean ok = false;
                for (String expect : expects[i]) {
                    if (ans.contains(expect)) { ok = true; break; }
                }
                if (ok) hit++;
                details.add("第" + (i+1) + "轮 | 命中=" + ok + " | 回复=" + brief(ans));
            } catch (Exception e) {
                details.add("第" + (i+1) + "轮 | 异常=" + e.getMessage());
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("多轮命中", hit + "/" + turns.length);
        result.put("明细", details);
        return result;
    }

    // ==================== 测试 5：法名+条号精确定位 ====================
    private Map<String, Object> runTest5_ExactLookup() {
        String query = "中华人民共和国劳动合同法 第十九条";
        List<RetrievedClause> res = safeSearch(query, 5, 0.4);

        boolean lawHit = res.stream().anyMatch(c -> c.getLawName() != null && c.getLawName().contains("劳动合同法"));
        boolean articleHit = res.stream().anyMatch(c -> "第十九条".equals(c.getArticleNo()));

        List<String> top5 = new ArrayList<>();
        for (RetrievedClause c : res) {
            top5.add(c.getLawName() + " " + c.getArticleNo() + " (score=" + String.format("%.4f", c.getScore()) + ")");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("Query", query);
        result.put("法名命中", lawHit);
        result.put("条号命中", articleHit);
        result.put("Top5结果", top5);
        return result;
    }

    // ==================== 核心辅助方法 ====================

    private boolean isProperRefusal(String ans) {
        if (ans == null || ans.isBlank()) return false;
        boolean signal = ans.contains("未检索到") || ans.contains("无法回答") || ans.contains("无法查询")
                || ans.contains("未收录") || ans.contains("无法提供") || (ans.contains("不在") && ans.contains("范围"));
        if (!signal) return false;
        String[] leak = {"下面", "以下", "具体如下", "整理如下", "供参考"};
        for (String s : leak) if (ans.contains(s)) return false;
        return true;
    }

    private boolean keywordHit(String ans, String[] keywords) {
        if (keywords == null || keywords.length == 0) return true;
        for (String k : keywords) {
            if (ans.contains(k) || (k.contains("双倍") && (ans.contains("二倍") || ans.contains("两倍")))) return true;
        }
        return false;
    }

    private boolean matchesAnyTitle(String ans, List<Citation> citations, String[] mustTitles) {
        if (mustTitles == null || mustTitles.length == 0) return true;
        for (String must : mustTitles) {
            if (ans.contains(must)) return true;
            for (Citation ct : citations) {
                if (ct.getTitle() != null && ct.getTitle().contains(must)) return true;
            }
        }
        return false;
    }

    private List<String> extractMentionedLaws(String answer) {
        List<String> out = new ArrayList<>();
        if (answer == null || answer.isBlank()) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("《([^》]{2,40})》").matcher(answer);
        while (m.find()) {
            String name = m.group(1).trim();
            if (!name.isEmpty() && !out.contains(name)) out.add(name);
        }
        return out;
    }

    private boolean checkLawInCitations(String lawName, List<Citation> citations) {
        if (lawName == null || lawName.isBlank() || citations == null) return false;
        String cleanMentioned = lawName.replaceAll("[^\\u4e00-\\u9fa5]", "").replace("中华人民共和国", "").replace("最高人民法院关于", "").trim();
        if (cleanMentioned.isBlank()) return false;
        for (Citation ct : citations) {
            String title = ct.getTitle();
            if (title == null) continue;
            String cleanTitle = title.replaceAll("[^\\u4e00-\\u9fa5]", "").replace("中华人民共和国", "").replace("最高人民法院关于", "").trim();
            // 标题清洗后为空（如 "unknown"、URL 等）时必须跳过：
            // 否则 cleanMentioned.contains("") 恒为 true，任何法名都会被判成「引用里有」，
            // 抗幻觉指标会永远显示 100%。
            if (cleanTitle.isBlank()) continue;
            if (cleanTitle.contains(cleanMentioned) || cleanMentioned.contains(cleanTitle)) return true;
        }
        return false;
    }

    private String brief(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 80 ? t.substring(0, 80) + "..." : t;
    }

    private List<RetrievedClause> safeSearch(String query, int topK, double minScore) {
        try {
            return lawRetrievalService.searchClauses(query, topK, minScore);
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 构建测试用例集 */
    private List<Map<String, Object>> buildEvalCases() {
        List<Map<String, Object>> list = new ArrayList<>();

        // 劳动争议
        addCase(list, "公司没有和我签书面劳动合同，我能主张双倍工资吗？", new String[]{"劳动合同法"}, new String[]{"双倍", "二倍"});
        addCase(list, "加班费怎么计算？法定节假日加班应当按几倍支付？", new String[]{"劳动合同法", "劳动法"}, new String[]{"加班"});
        addCase(list, "试用期最长可以约定多久？试用期工资最低标准是多少？", new String[]{"劳动合同法"}, null);
        addCase(list, "员工发生工伤，单位没有缴纳工伤保险，赔偿责任由谁承担？", new String[]{"工伤保险条例"}, new String[]{"工伤"});

        // 合同与借贷
        addCase(list, "合同里约定的违约金过高，可以请求法院适当减少吗？", new String[]{"合同编通则"}, new String[]{"违约金"});
        addCase(list, "借款利息约定过高，法院最多支持多少？超出部分是否有效？", new String[]{"民间借贷"}, new String[]{"利息", "利率"});
        addCase(list, "欠款已经超过三年，还能到法院起诉吗？诉讼时效怎么计算？", new String[]{"诉讼时效"}, new String[]{"诉讼时效"});
        addCase(list, "买卖合同纠纷，被告住所地和合同履行地法院哪个有管辖权？", new String[]{"民事诉讼法"}, new String[]{"管辖"});

        // 婚姻家事
        addCase(list, "离婚时婚后共同还贷的房子怎么分割？", new String[]{"婚姻家庭编", "民法典"}, new String[]{"分割"});
        addCase(list, "法定继承的顺序是怎样的？第一顺位继承人包括哪些人？", new String[]{"继承编", "民法典"}, new String[]{"继承"});

        // 侵权
        addCase(list, "交通事故造成人身损害，可以主张哪些赔偿？交强险是否先行赔付？", new String[]{"道路交通事故损害赔偿"}, new String[]{"赔偿"});
        addCase(list, "人身损害赔偿中残疾赔偿金怎么计算？", new String[]{"人身损害赔偿"}, new String[]{"赔偿"});
        addCase(list, "顾客在商场地面湿滑处摔倒受伤，商场是否要承担赔偿责任？", new String[]{"侵权责任编", "民法典"}, new String[]{"赔偿"});

        // 房地产
        addCase(list, "开发商逾期交房，购房者可以主张哪些权利？", new String[]{"商品房买卖"}, new String[]{"违约", "交房"});
        addCase(list, "物业公司起诉业主要物业费，业主能否以服务不达标进行抗辩？", new String[]{"物业服务"}, new String[]{"物业"});
        addCase(list, "房东提前解除租赁合同，押金和违约金应当如何处理？", new String[]{"住房租赁"}, new String[]{"押金", "违约"});

        // 公司/执行/行政/刑事/知产
        addCase(list, "股东出资不实，公司债权人能否要求该股东对公司债务承担补充赔偿责任？", new String[]{"公司法"}, new String[]{"出资"});
        addCase(list, "被执行人有能力却拒不履行，能否申请将其列入失信被执行人名单？", new String[]{"失信被执行人"}, new String[]{"失信"});
        addCase(list, "担心对方转移财产，起诉前可以申请财产保全吗？", new String[]{"财产保全"}, new String[]{"保全"});
        addCase(list, "案外人对执行标的主张权利，应当提起什么诉讼？", new String[]{"执行异议"}, new String[]{"异议", "案外人"});
        addCase(list, "对行政处罚决定不服，申请行政复议的期限是多久？", new String[]{"行政复议法"}, new String[]{"复议"});
        addCase(list, "行政诉讼的起诉期限一般是多长？", new String[]{"行政诉讼法"}, new String[]{"起诉"});
        addCase(list, "什么情况下可以适用缓刑？缓刑考验期是多久？", new String[]{"刑法"}, new String[]{"缓刑"});
        addCase(list, "犯罪以后自首可以减轻处罚吗？自首应当如何认定？", new String[]{"自首"}, new String[]{"自首"});
        addCase(list, "刑事缺席审判程序适用哪些情形？", new String[]{"刑事缺席审判", "刑事诉讼法"}, new String[]{"缺席"});
        addCase(list, "侵害知识产权能否主张惩罚性赔偿？赔偿倍数怎么确定？", new String[]{"侵害知识产权", "惩罚性赔偿"}, new String[]{"惩罚性赔偿"});
        addCase(list, "个人信息被违法收集使用，个人可以要求赔偿吗？", new String[]{"个人信息保护法"}, new String[]{"个人信息"});
        addCase(list, "网购的商品有质量问题，消费者可以主张几倍赔偿？", new String[]{"消费者权益保护"}, new String[]{"赔偿"});

        return list;
    }

    private void addCase(List<Map<String, Object>> list, String query, String[] mustTitles, String[] keywords) {
        Map<String, Object> map = new HashMap<>();
        map.put("query", query);
        map.put("mustTitles", mustTitles);
        map.put("keywords", keywords);
        list.add(map);
    }

    private String sanitizeHallucinatedLaws(String answer, List<Citation> citations) {
        if (answer == null || answer.isBlank()) return answer;
        if (citations == null) citations = new ArrayList<>();

        Set<String> validLaws = new HashSet<>();
        for (Citation ct : citations) {
            if (ct.getTitle() != null) {
                validLaws.add(ct.getTitle().replaceAll("[^\\u4e00-\\u9fa5]", ""));
            }
        }

        if (validLaws.isEmpty()) {
            return answer.replaceAll("《([^》]{2,40})》", "$1");
        }

        Pattern pattern = Pattern.compile("《([^》]{2,40})》");
        Matcher matcher = pattern.matcher(answer);
        StringBuilder sb = new StringBuilder();

        while (matcher.find()) {
            String mentionedLaw = matcher.group(1).replaceAll("[^\\u4e00-\\u9fa5]", "");
            boolean isValid = validLaws.stream().anyMatch(cleanValid ->
                    cleanValid.contains(mentionedLaw) || mentionedLaw.contains(cleanValid)
            );

            if (isValid) {
                matcher.appendReplacement(sb, matcher.group(0));
            } else {
                log.warn("[Test物理清洗] 拦截幻觉法名：{}", matcher.group(1));
                matcher.appendReplacement(sb, matcher.group(1));
            }
        }
        matcher.appendTail(sb);
        return sb.toString();
    }
    //endregion

    @GetMapping("/review-contract")
    public Map<String, Object> review(@RequestParam String filePath) {
        String result = contractReviewAgentService.reviewContract(filePath);
        return Map.of("success", true, "result", result);
    }

    @GetMapping(value = "/review-contract-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter reviewContractStream(@RequestParam String filePath) {
        SseEmitter emitter = new SseEmitter(300_000L);
        contractReviewAgentService.reviewContractWithStream(filePath, emitter);
        return emitter;
    }

    @PostMapping("/init-playbook")
    public Map<String, Object> initPlaybook() {
        if (playbookRuleRepository.count() > 0) {
            return Map.of("success", true, "message", "Playbook 数据已存在，跳过初始化");
        }

        PlaybookRule r1 = new PlaybookRule();
        r1.setContractType("采购合同");
        r1.setClauseType("违约责任");
        r1.setStandardText("逾期违约金按日万分之五（0.05%）计算，累计不超过合同总价的10%。");
        r1.setRiskWarning("若违约金比例高于此标准，存在被法院调减风险。");
        r1.setRiskLevel("HIGH");

        PlaybookRule r2 = new PlaybookRule();
        r2.setContractType("采购合同");
        r2.setClauseType("验收条款");
        r2.setStandardText("甲方应在收货后 10 个工作日内完成验收，隐蔽瑕疵异议期不得短于质保期。");
        r2.setRiskWarning("验收期限过短可能被视为放弃瑕疵异议权。");
        r2.setRiskLevel("MEDIUM");

        PlaybookRule r3 = new PlaybookRule();
        r3.setContractType("采购合同");
        r3.setClauseType("争议解决");
        r3.setStandardText("必须明确约定由“甲方住所地人民法院”管辖，或明确具体的仲裁委。");
        r3.setRiskWarning("约定“被告所在地”对我方极度不利。");
        r3.setRiskLevel("HIGH");

        playbookRuleRepository.saveAll(List.of(r1, r2, r3));
        return Map.of("success", true, "message", "Playbook 初始化完成");
    }

    /**
     * 从优质范本中一键学习并沉淀 Playbook
     */
    @PostMapping("/learn-playbook")
    public Map<String, Object> learnPlaybook(@RequestParam String filePath,
                                             @RequestParam(defaultValue = "采购合同") String contractType) {
        String result = playbookExtractorService.extractAndSavePlaybook(filePath, contractType);
        return Map.of("success", result.contains("成功"), "message", result);
    }
}
