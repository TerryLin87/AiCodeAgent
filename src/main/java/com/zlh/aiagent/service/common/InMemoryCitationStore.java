package com.zlh.aiagent.service.common;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.zlh.aiagent.data.common.RetrievalResult;
import com.zlh.aiagent.tools.ToolCallGuard;
import com.zlh.aiagent.utils.ReviewTrace;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;

/**
 * 进程内引用缓存实现：30 分钟 TTL、最多 2000 条，按 session 前缀分桶。
 *
 * <p>用前缀分桶而不是嵌套 Map，是为了让“会话清理”和“全局桶”共用同一个
 * Caffeine 实例，TTL/容量策略只维护一份。</p>
 */
@Service
public class InMemoryCitationStore implements CitationStore {

    private final ConcurrentMap<String, RetrievalResult> cache =
            Caffeine.newBuilder()
                    .maximumSize(2_000)
                    .expireAfterWrite(Duration.ofMinutes(30))
                    .<String, RetrievalResult>build()
                    .asMap();

    @Override
    public void register(String sessionId, String sourceId, RetrievalResult result) {
        if (sourceId == null || sourceId.isBlank() || result == null) {
            return;
        }
        cache.putIfAbsent(key(sessionId, sourceId), result);
    }

    @Override
    public RetrievalResult find(String sessionId, String sourceId) {
        if (sourceId == null || sourceId.isBlank()) {
            return null;
        }
        if (sessionId != null) {
            RetrievalResult hit = cache.get(key(sessionId, sourceId));
            if (hit != null) {
                return hit;
            }
        }
        return cache.get(key(null, sourceId));
    }

    @Override
    public Map<String, RetrievalResult> findAll(String sessionId) {
        Map<String, RetrievalResult> merged = new java.util.HashMap<>();
        String globalPrefix = key(null, "");
        String sessionPrefix = sessionId == null ? null : key(sessionId, "");
        for (Map.Entry<String, RetrievalResult> e : cache.entrySet()) {
            String k = e.getKey();
            if (k.startsWith(globalPrefix)) {
                merged.putIfAbsent(k.substring(globalPrefix.length()), e.getValue());
            } else if (sessionPrefix != null && k.startsWith(sessionPrefix)) {
                merged.put(k.substring(sessionPrefix.length()), e.getValue());
            }
        }
        return merged;
    }

    @Override
    public String registerAll(List<? extends RetrievalResult> results) {
        return registerAll(ToolCallGuard.getCurrentSession(), results);
    }

    @Override
    public String registerAll(String sessionId, List<? extends RetrievalResult> results) {
        if (results == null || results.isEmpty()) {
            return "";
        }
        Set<String> ids = new LinkedHashSet<>();
        for (RetrievalResult r : results) {
            if (r == null) {
                continue;
            }
            String id = r.getSourceId();
            if (id != null && !id.isBlank()) {
                // 会话桶供本会话精确提取；全局桶供详情页按 sourceId 反查
                register(sessionId, id, r);
                register(null, id, r);
                ids.add(id);
            }
        }
        ReviewTrace.stage("引用·登记", "inCount", results.size(),
                "registered", ids.size(), "cacheSize", cache.size());
        return ids.isEmpty() ? "" : "\n[ref:" + String.join(",", ids) + "]";
    }

    @Override
    public void clearSession(String sessionId) {
        if (sessionId == null) {
            return;
        }
        String prefix = key(sessionId, "");
        cache.keySet().removeIf(k -> k.startsWith(prefix));
    }

    @Override
    public void clearAll() {
        cache.clear();
    }

    @Override
    public int size() {
        return cache.size();
    }

    private static String key(String sessionId, String sourceId) {
        return (sessionId == null ? "" : sessionId) + "|" + sourceId;
    }
}
