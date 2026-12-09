package com.zlh.aiagent.service.law;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.utils.ReviewTrace;
import com.zlh.aiagent.utils.TraceRefs;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * Cross-Encoder 精排（可选，默认关闭）。
 *
 * <p>向量召回 + 本地加权重排是“双塔”思路：查询与法条各自编码后算相似度，
 * 对“语义相近但条款不相关”的候选区分力有限。本类把本地排序后的候选池
 * 交给 Cross-Encoder（默认 SiliconFlow 的 BAAI/bge-reranker-v2-m3）逐条打分，
 * 由模型直接判断“查询-条款”相关性，缓解相关条款被 topK 截断的问题。</p>
 *
 * <p>工程约束：</p>
 * <ul>
 *   <li>失败降级：接口超时 / 非 2xx / 返回缺字段时，回退本地排序，不阻断检索；</li>
 *   <li>候选池上限 {@code max-candidates}：精排调用条数可控，避免延迟与费用放大；</li>
 *   <li>候选数不超过 topK 时不发起远端调用，保持纯本地路径；</li>
 *   <li>不修改候选的 score 字段：分数仍代表向量相似度，精排只影响顺序。</li>
 * </ul>
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "agent.law.rerank.enabled", havingValue = "true")
public class LawRerankService {

    /** 单条候选送入精排时的正文截断长度：法条正文通常远小于该值 */
    private static final int DOC_MAX_CHARS = 800;

    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int maxCandidates;
    private final RestTemplate restTemplate;

    public LawRerankService(
            @Value("${agent.law.rerank.base-url:https://api.siliconflow.cn/v1}") String baseUrl,
            @Value("${agent.law.rerank.api-key:${embedding.key:}}") String apiKey,
            @Value("${agent.law.rerank.model:BAAI/bge-reranker-v2-m3}") String model,
            @Value("${agent.law.rerank.max-candidates:30}") int maxCandidates,
            @Value("${agent.law.rerank.timeout-ms:3000}") int timeoutMs) {
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.maxCandidates = Math.max(1, maxCandidates);
        this.restTemplate = buildRestTemplate(timeoutMs);
    }

    private static RestTemplate buildRestTemplate(int timeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Math.max(500, timeoutMs));
        factory.setReadTimeout(Math.max(500, timeoutMs));
        return new RestTemplate(factory);
    }

    /**
     * 精排候选池大小：至少覆盖 topK，最多 maxCandidates，且不超过实际候选数。
     */
    public int poolSize(int topK, int candidateCount) {
        return Math.min(candidateCount, Math.max(Math.max(1, topK), maxCandidates));
    }

    /**
     * 对本地排序后的候选池做 Cross-Encoder 精排，返回前 topK 条。
     *
     * <p>任何异常都降级为 {@code pool} 的原始顺序，保证检索主链路可用。</p>
     */
    public List<RetrievedClause> rerank(String query, List<RetrievedClause> pool, int topK) {
        if (pool == null || pool.isEmpty()) {
            return List.of();
        }
        List<RetrievedClause> limited = pool.size() > maxCandidates
                ? pool.subList(0, maxCandidates) : pool;
        List<RetrievedClause> fallback = limited.stream().limit(topK).toList();

        // 候选不足 / 未配置密钥：无须远端精排，保持纯本地路径
        if (limited.size() <= topK || apiKey == null || apiKey.isBlank()) {
            return fallback;
        }

        long t = System.currentTimeMillis();
        try {
            JSONArray documents = new JSONArray();
            for (RetrievedClause c : limited) {
                documents.add(toDocument(c));
            }
            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("query", query);
            body.put("documents", documents);
            body.put("top_n", Math.min(topK, limited.size()));
            body.put("return_documents", false);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(apiKey);

            String url = baseUrl.endsWith("/") ? baseUrl + "rerank" : baseUrl + "/rerank";
            String raw = restTemplate.postForObject(url, new HttpEntity<>(body.toJSONString(), headers), String.class);
            JSONObject resp = raw == null ? null : JSON.parseObject(raw);
            JSONArray results = resp == null ? null : resp.getJSONArray("results");
            if (results == null || results.isEmpty()) {
                log.warn("Cross-Encoder 精排返回空，降级为本地排序: query={}", query);
                return fallback;
            }

            // 按接口返回的 index 重排；接口漏返回的候选按本地顺序补齐，避免静默丢条
            List<RetrievedClause> reordered = new ArrayList<>(limited.size());
            boolean[] picked = new boolean[limited.size()];
            for (int i = 0; i < results.size(); i++) {
                JSONObject item = results.getJSONObject(i);
                Integer indexValue = item.getInteger("index");
                int index = indexValue == null ? -1 : indexValue;
                if (index >= 0 && index < limited.size() && !picked[index]) {
                    picked[index] = true;
                    reordered.add(limited.get(index));
                }
            }
            for (int i = 0; i < limited.size(); i++) {
                if (!picked[i]) {
                    reordered.add(limited.get(i));
                }
            }

            List<RetrievedClause> finalList = reordered.stream().limit(topK).toList();
            log.info("Cross-Encoder 精排完成: query={}, pool={}, topK={}, costMs={}",
                    query, limited.size(), topK, System.currentTimeMillis() - t);
            ReviewTrace.span("检索·精排", t, "model", model, "pool", limited.size(), "topK", topK,
                    "refs", TraceRefs.refBrief(finalList));
            return finalList;
        } catch (Exception e) {
            log.warn("Cross-Encoder 精排失败，降级为本地排序: query={}, error={}", query, e.getMessage());
            ReviewTrace.error("检索·精排失败", e, "model", model, "pool", limited.size());
            return fallback;
        }
    }

    /** 法名 + 条号 + 正文；正文过长时截断，控制请求体大小。 */
    private static String toDocument(RetrievedClause c) {
        String lawName = c.getLawName() == null ? "" : c.getLawName();
        String articleNo = c.getArticleNo() == null ? "" : c.getArticleNo();
        String content = c.getContent() == null ? "" : c.getContent();
        if (content.length() > DOC_MAX_CHARS) {
            content = content.substring(0, DOC_MAX_CHARS);
        }
        return lawName + " " + articleNo + "\n" + content;
    }
}
