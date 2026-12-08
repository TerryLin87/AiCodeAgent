package com.zlh.aiagent.service.law.source;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.zlh.aiagent.config.LawApiProperties;
import com.zlh.aiagent.data.law.LawQuery;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.instances.ILawDataSource;
import com.zlh.aiagent.utils.ReviewTrace;
import com.zlh.aiagent.utils.TraceRefs;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 北大法宝数据源（企业 API 形态）。
 *
 * <p>法宝对外有两种接入形态：
 * <ul>
 *   <li>MCP 网关：{@code https://apim-gateway.pkulaw.com}，Header 用
 *       {@code Authorization: Bearer <Token>}，工具含 {@code search_article} /
 *       {@code get_article} / {@code search_case} 等；此形态建议挂到 MCP 客户端，
 *       由模型自主调用，不经过本类。</li>
 *   <li>企业 API：商务开通后拿到 REST 接口，即本类实现——与元典同构，
 *       只需把结果归一化为 {@link RetrievedClause}。</li>
 * </ul>
 *
 * <p>无论走哪种形态，都经 {@link ILawDataSource} 汇入聚合器，主链路代码无需再改。</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "agent.law.pkulaw.enabled", havingValue = "true")
public class PkulawLawSource implements ILawDataSource {

    @Autowired
    private LawApiProperties props;

    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(Duration.ofSeconds(5))
            .readTimeout(Duration.ofSeconds(10))
            .writeTimeout(Duration.ofSeconds(5))
            .build();

    @Override
    public String name() {
        return props.getPkulaw().getName();
    }

    @Override
    public boolean enabled() {
        LawApiProperties.Pkulaw cfg = props.getPkulaw();
        return cfg.isEnabled() && cfg.getToken() != null && !cfg.getToken().isBlank();
    }

    @Override
    public List<RetrievedClause> search(LawQuery query) {
        LawApiProperties.Pkulaw cfg = props.getPkulaw();
        if (!enabled() || query == null || query.getKeyword() == null || query.getKeyword().isBlank()) {
            return List.of();
        }
        long start = System.currentTimeMillis();

        JSONObject payload = new JSONObject();
        payload.put("query", query.getKeyword());
        if (query.getArticleNo() != null) {
            payload.put("articleNo", query.getArticleNo());
        }
        if (query.getLawName() != null) {
            payload.put("lawName", query.getLawName());
        }
        payload.put("pageSize", query.getTopK() > 0 ? query.getTopK() : cfg.getTopK());
        if (query.getValidityStatus() != null) {
            payload.put("effectiveness", query.getValidityStatus());
        }
        if (query.getRegion() != null) {
            payload.put("region", query.getRegion());
        }
        if (query.getDateFrom() != null) {
            payload.put("startDate", query.getDateFrom());
        }
        if (query.getDateTo() != null) {
            payload.put("endDate", query.getDateTo());
        }

        String url = trimSlash(cfg.getBaseUrl()) + cfg.getSearchPath();
        JSONObject resp = null;
        try {
            resp = LawHttpSupport.postJson(client, url, payload,
                    "Authorization", "Bearer " + cfg.getToken(), cfg.getTimeoutMs());
        } catch (Exception e) {
            log.warn("法宝检索失败: keyword={}, err={}", query.getKeyword(), e.getMessage());
            ReviewTrace.error("检索·法宝", e, "keyword", query.getKeyword());
        }

        List<RetrievedClause> clauses = parse(resp, cfg);
        log.info("法宝检索: keyword={}, 命中={}, cost={}ms",
                query.getKeyword(), clauses.size(), System.currentTimeMillis() - start);
        ReviewTrace.span("检索·法宝", start, "keyword", query.getKeyword(),
                "hits", clauses.size(), "refs", TraceRefs.refBrief(clauses));
        return clauses;
    }

    /** 容错解析：兼容 data / result / lawList 等结果容器与多候选字段名。 */
    private List<RetrievedClause> parse(JSONObject resp, LawApiProperties.Pkulaw cfg) {
        JSONArray arr = LawHttpSupport.firstArray(resp, "data", "items", "lawList", "result", "results");
        if (arr == null || arr.isEmpty()) {
            return List.of();
        }
        int limit = cfg.getTopK() > 0 ? cfg.getTopK() : 10;
        List<RetrievedClause> out = new ArrayList<>();
        int n = 0;
        for (int i = 0; i < arr.size() && n < limit; i++) {
            JSONObject o = arr.getJSONObject(i);
            if (o == null) {
                continue;
            }
            String content = LawHttpSupport.firstString(o, "content", "text", "articleContent", "provision");
            String lawName = LawHttpSupport.firstString(o, "lawName", "lawTitle", "title", "name");
            String articleNo = LawHttpSupport.firstString(o, "articleNo", "article", "clauseNo", "number");
            String chapter = LawHttpSupport.firstString(o, "chapter", "chapterTitle");
            String sourceUrl = LawHttpSupport.firstString(o, "sourceUrl", "url", "link");
            String validity = LawHttpSupport.firstString(o, "validityStatus", "effectiveness", "status");
            String effectiveDate = LawHttpSupport.firstString(o, "effectiveDate", "publishDate", "date");
            String practiceArea = LawHttpSupport.firstString(o, "practiceArea", "field");
            if (content == null && lawName == null) {
                continue;
            }
            double score = Math.max(0.2, cfg.getBaseScore() - n * 0.02);
            out.add(new RetrievedClause(content, lawName, articleNo, chapter, sourceUrl, score,
                    "law", effectiveDate, null, validity, "law", practiceArea));
            n++;
        }
        return out;
    }

    private static String trimSlash(String url) {
        if (url == null) {
            return "";
        }
        String u = url.trim();
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }
}
