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
 * 华宇元典开放平台数据源（HTTP 主链路）。
 *
 * <p>元典开放平台以 HTTP 接口对外，鉴权头 {@code X-API-Key}，按积分计费
 * （检索类 5 积分 / 次、详情类 1 积分 / 次）。本类只做“检索 → 归一化为
 * {@link RetrievedClause}”，不做重排，重排交由 {@code LawRetrievalService} 统一处理。</p>
 *
 * <p>元典另有“法律 MCP”形态（工具名如 {@code yuandian_rh_ft_search}）。
 * 这里刻意走 HTTP 而非让模型自主调用 MCP：检索是可枚举、可计费的前置步骤，
 * 走 HTTP 才能做缓存、预算控制与结果归一化。</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "agent.law.yuandian.enabled", havingValue = "true")
public class YuandianLawSource implements ILawDataSource {

    @Autowired
    private LawApiProperties props;

    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(Duration.ofSeconds(5))
            .readTimeout(Duration.ofSeconds(10))
            .writeTimeout(Duration.ofSeconds(5))
            .build();

    @Override
    public String name() {
        return props.getYuandian().getName();
    }

    @Override
    public boolean enabled() {
        LawApiProperties.Yuandian cfg = props.getYuandian();
        return cfg.isEnabled() && cfg.getApiKey() != null && !cfg.getApiKey().isBlank();
    }

    @Override
    public List<RetrievedClause> search(LawQuery query) {
        LawApiProperties.Yuandian cfg = props.getYuandian();
        if (!enabled() || query == null || query.getKeyword() == null || query.getKeyword().isBlank()) {
            return List.of();
        }
        long start = System.currentTimeMillis();

        JSONObject payload = new JSONObject();
        payload.put("keyword", query.getKeyword());
        if (query.getArticleNo() != null) {
            payload.put("articleNo", query.getArticleNo());
        }
        if (query.getLawName() != null) {
            payload.put("lawName", query.getLawName());
        }
        payload.put("topK", query.getTopK() > 0 ? query.getTopK() : cfg.getTopK());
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
                    "X-API-Key", cfg.getApiKey(), cfg.getTimeoutMs());
        } catch (Exception e) {
            log.warn("元典检索失败: keyword={}, err={}", query.getKeyword(), e.getMessage());
            ReviewTrace.error("检索·元典", e, "keyword", query.getKeyword());
//            throw e; // 交由聚合器容错，单源失败不影响本地数据源召回
        }

        List<RetrievedClause> clauses = parse(resp, cfg);
        log.info("元典检索: keyword={}, 命中={}, cost={}ms",
                query.getKeyword(), clauses.size(), System.currentTimeMillis() - start);
        ReviewTrace.span("检索·元典", start, "keyword", query.getKeyword(),
                "hits", clauses.size(), "refs", TraceRefs.refBrief(clauses));
        return clauses;
    }

    /** 容错解析：字段名按多候选兼容，缺 content 与 lawName 的条目直接丢弃。 */
    private List<RetrievedClause> parse(JSONObject resp, LawApiProperties.Yuandian cfg) {
        JSONArray arr = LawHttpSupport.firstArray(resp, "data", "items", "list", "result", "results", "laws");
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
            String content = LawHttpSupport.firstString(o, "content", "text", "articleText", "provision");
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
            // 元典检索不返回相关度分数：按名次递减给分，使远端结果可与本地结果同池排序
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
