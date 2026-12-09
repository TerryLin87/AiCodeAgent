package com.zlh.aiagent.service.law.source;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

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

    // ==================== 生产级加固：缓存 + 日配额 ====================

    /**
     * 检索结果缓存：元典按积分计费（检索类 5 积分/次），
     * 同一查询（关键词+条号+法名+topK）在 TTL 内直接复用，不重复扣费。
     * 懒初始化：TTL/容量来自配置，单测环境未走 Spring 时也能独立使用。
     */
    private volatile Cache<String, List<RetrievedClause>> resultCache;

    /** 配额计数所属日期；跨天自动重置。 */
    private LocalDate quotaDate = LocalDate.now();

    /** 当日已发起的远端请求数（成败均计，保护预算）。 */
    private final AtomicInteger usedToday = new AtomicInteger();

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

        // 1) 缓存优先：命中直接返回，不再扣费
        String key = cacheKey(query);
        List<RetrievedClause> cached = cache().getIfPresent(key);
        if (cached != null) {
            log.info("元典检索命中缓存: keyword={}, hits={}, 剩余配额={}",
                    query.getKeyword(), cached.size(), remainingQuota(cfg));
            ReviewTrace.stage("检索·元典", "keyword", query.getKeyword(),
                    "hits", cached.size(), "cacheHit", true);
            return cached;
        }

        // 2) 日配额：超限当日降级为仅本地源
        if (!tryAcquireQuota(cfg)) {
            log.warn("元典日配额已用尽（{}/日），本次检索降级为仅本地源: keyword={}",
                    cfg.getDailyQuota(), query.getKeyword());
            ReviewTrace.event("检索·元典·配额耗尽", "keyword", query.getKeyword(),
                    "quota", cfg.getDailyQuota());
            return List.of();
        }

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
        // 只缓存“成功且非空”的结果：空结果/失败不缓存，避免把一次抖动画成永久降级
        if (resp != null && !clauses.isEmpty()) {
            cache().put(key, clauses);
        }
        log.info("元典检索: keyword={}, 命中={}, cost={}ms, 剩余配额={}",
                query.getKeyword(), clauses.size(), System.currentTimeMillis() - start, remainingQuota(cfg));
        ReviewTrace.span("检索·元典", start, "keyword", query.getKeyword(),
                "hits", clauses.size(), "cacheHit", false, "refs", TraceRefs.refBrief(clauses));
        return clauses;
    }

    // ==================== 缓存与配额辅助 ====================

    /** 缓存 key：同一关键词 + 条号 + 法名 + topK 视为同一次检索。 */
    private static String cacheKey(LawQuery q) {
        return (q.getKeyword() == null ? "" : q.getKeyword().trim())
                + "|" + nz(q.getArticleNo()) + "|" + nz(q.getLawName()) + "|" + q.getTopK();
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }

    /** 懒构建缓存（TTL / 容量读配置，默认 10 分钟 / 500 条）。 */
    private Cache<String, List<RetrievedClause>> cache() {
        Cache<String, List<RetrievedClause>> c = resultCache;
        if (c == null) {
            synchronized (this) {
                c = resultCache;
                if (c == null) {
                    LawApiProperties.Yuandian cfg = props.getYuandian();
                    long ttl = cfg.getCacheTtlMinutes() > 0 ? cfg.getCacheTtlMinutes() : 10;
                    int max = cfg.getCacheMaxSize() > 0 ? cfg.getCacheMaxSize() : 500;
                    c = Caffeine.newBuilder()
                            .maximumSize(max)
                            .expireAfterWrite(Duration.ofMinutes(ttl))
                            .build();
                    resultCache = c;
                }
            }
        }
        return c;
    }

    /** 申请一次远端调用配额；quota<=0 表示不限制。 */
    private boolean tryAcquireQuota(LawApiProperties.Yuandian cfg) {
        int quota = cfg.getDailyQuota();
        if (quota <= 0) {
            return true;
        }
        LocalDate today = LocalDate.now();
        synchronized (this) {
            if (!today.equals(quotaDate)) {
                quotaDate = today;
                usedToday.set(0);
            }
            if (usedToday.get() >= quota) {
                return false;
            }
            usedToday.incrementAndGet();
            return true;
        }
    }

    /** 当日剩余配额（quota<=0 时返回 -1 表示不限制）。 */
    private int remainingQuota(LawApiProperties.Yuandian cfg) {
        int quota = cfg.getDailyQuota();
        if (quota <= 0) {
            return -1;
        }
        synchronized (this) {
            if (!LocalDate.now().equals(quotaDate)) {
                quotaDate = LocalDate.now();
                usedToday.set(0);
            }
            return Math.max(0, quota - usedToday.get());
        }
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
