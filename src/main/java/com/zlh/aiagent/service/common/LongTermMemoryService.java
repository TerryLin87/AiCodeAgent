package com.zlh.aiagent.service.common;

import com.zlh.aiagent.data.common.MemoryDocument;
import com.zlh.aiagent.utils.UserContext;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.filter.MetadataFilterBuilder;
import dev.langchain4j.store.embedding.milvus.v2.MilvusV2EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.milvus.v2.MilvusV2EmbeddingStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * 长期记忆服务（向量持久化到 Milvus {@code chat_memory} 集合）。
 *
 * <p>本次改造（Day3-4）：
 * <ol>
 *   <li><b>写入前去重</b>：{@code storeMemory} 前先在 Milvus 里做一次相似度检索，
 *       若已存在相似度 ≥ {@link #dedupeThreshold}（默认 0.85）的同会话同角色内容则跳过，
 *       彻底堵死回声室的"写回"源头——配合 CodeAgentLoopService 里"长期记忆注入
 *       System Prompt 而不是用户消息"的改造，记忆库只存干净的用户/助手原话。</li>
 *   <li>去重检索<b>复用同一 Semaphore</b>，和写入共享 2 个 embedding 并发上限，
 *       避免去重检查打破原有的流控。</li>
 *   <li>空内容/过短内容（&lt; 4 字符）直接跳过，不写无意义条目。</li>
 * </ol>
 *
 * <p><b>阈值取舍（面试要点）</b>：
 * 0.85 是经验值——太高（如 0.95）会让改写过的同义句重复入库；太低（如 0.7）会误杀
 * 真正不同的内容。代码里把阈值做成配置项 {@code agent.memory.dedupe-threshold}，
 * 可根据实际语料微调。去重<b>仅在同会话 + 同角色内</b>做，避免跨会话误判（两个不同用户
 * 说同一句话是合法的）。
 */
@Slf4j
@Service
public class LongTermMemoryService {

    //region 【A】依赖注入与配置常量

    @Autowired
    @Qualifier("chatMemoryStore")
    private MilvusV2EmbeddingStore embeddingStore;

    @Autowired
    private EmbeddingModel embeddingModel;

    /** 写入前去重的相似度阈值，可通过配置覆盖 */
    @Value("${agent.memory.dedupe-threshold:0.85}")
    private double dedupeThreshold;

    /** 去重检索的候选数（取最相似的 1 条足以判断是否重复） */
    private static final int DEDUPE_TOP_K = 3;

    /** 过短内容直接不入库，避免"嗯""好"等无意义碎片占用向量库 */
    private static final int MIN_CONTENT_LENGTH = 4;

    /** 会话隔离检索的候选放大倍数：先多召回再按 sessionId 过滤，避免过滤后条数不足 */
    private static final int SESSION_FILTER_RECALL_FACTOR = 5;
    /** 会话隔离检索时候选上限，防止放大后一次拉回过多向量 */
    private static final int MAX_SESSION_FILTER_CANDIDATES = 50;

    private static final String COLLECTION_NAME = "chat_memory";
    private final Semaphore embeddingSemaphore = new Semaphore(2);

    /** 长期记忆总开关：关闭后既不写入也不检索，纯业务场景可关以省一次远程 embedding 调用 */
    @Value("${agent.memory.enabled:true}")
    private boolean memoryEnabled;

    /** 检索失败后的冷却时长（毫秒）：冷却期内直接跳过，避免向不可用的 embedding 端点每次请求都重试 */
    @Value("${agent.memory.fail-cooldown-ms:60000}")
    private long failCooldownMs;

    /** 获取 embedding 并发许可的最长等待（毫秒），避免为一次记忆检索无限排队 */
    @Value("${agent.memory.acquire-timeout-ms:2000}")
    private long acquireTimeoutMs;

    /** 连续失败后的冷却截止时间戳（epoch 毫秒） */
    private final AtomicLong failCooldownUntil = new AtomicLong(0L);

    /**
     * 检索隔离范围：
     * <ul>
     *   <li>{@code session}（默认）：只召回当前会话写入的记忆；</li>
     *   <li>{@code user}：同一用户跨会话召回（律所个人助手推荐）；</li>
     *   <li>{@code tenant}：同一租户内跨会话召回；</li>
     *   <li>{@code global}：全局召回，仅适合单用户部署。</li>
     * </ul>
     */
    @Value("${agent.memory.isolation:session}")
    private String isolation;

    //endregion

    //region 【B】写入长期记忆（带去重）

    /**
     * 将一段对话存入长期记忆（带写入前去重）。
     *
     * @param sessionId 会话ID，去重仅在同会话内生效
     * @param role      user / assistant
     * @param content   文本内容
     */
    public void storeMemory(String sessionId, String role, String content) {
        if (!memoryEnabled) {
            return;
        }
        if (content == null || content.isBlank() || content.length() < MIN_CONTENT_LENGTH) {
            log.debug("跳过过短/空内容的长期记忆写入, role={}, len={}", role,
                    content == null ? 0 : content.length());
            return;
        }

        try {
            embeddingSemaphore.acquire();
            try {
                // 1) 先做去重检查：同会话 + 同角色 下，是否已有高度相似的条目
                Embedding emb = embeddingModel.embed(content).content();

                MilvusV2EmbeddingSearchRequest dedupReq = MilvusV2EmbeddingSearchRequest.milvusBuilder()
                        .queryEmbedding(emb)
                        .query(content)
                        .maxResults(DEDUPE_TOP_K)
                        .minScore(dedupeThreshold)
                        .build();
                EmbeddingSearchResult<TextSegment> dup = embeddingStore.search(dedupReq);
                boolean isDuplicate = false;
                if (dup.matches() != null) {
                    for (EmbeddingMatch<TextSegment> m : dup.matches()) {
                        Metadata meta = m.embedded().metadata();
                        String mSession = meta.getString("sessionId");
                        String mRole = meta.getString("role");
                        // 仅在同会话 + 同角色内判重
                        if (Objects.equals(sessionId, mSession) && Objects.equals(role, mRole)) {
                            log.debug("长期记忆写入被去重跳过, session={}, role={}, score={}, content={}",
                                    sessionId, role, String.format("%.3f", m.score()),
                                    truncate(content, 60));
                            isDuplicate = true;
                            break;
                        }
                    }
                }
                if (isDuplicate) {
                    return;
                }

                // 2) 真正写入
                Metadata metadata = new Metadata();
                metadata.put("sessionId", sessionId == null ? "" : sessionId);
                metadata.put("role", role);
                metadata.put("timestamp", LocalDateTime.now().toString());
                metadata.put("type", "conversation");
                // 用户/租户维度：供 user/tenant 隔离检索与按用户删除
                Long userId = UserContext.getUserId();
                String tenantId = UserContext.getTenantId();
                metadata.put("userId", userId == null ? "" : String.valueOf(userId));
                metadata.put("tenantId", tenantId == null ? "" : tenantId);

                TextSegment segment = TextSegment.from(content, metadata);
                String id = embeddingStore.add(emb, segment);
                log.debug("已存储长期记忆: id={}, session={}, role={}, len={}",
                        id, sessionId, role, content.length());

            } finally {
                embeddingSemaphore.release();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("长期记忆写入被中断");
        } catch (Exception e) {
            log.error("存储长期记忆失败", e);
        }
    }

    //endregion

    //region 【C】检索相关历史记忆

    /**
     * 检索相关的历史记忆（默认按会话隔离）。
     *
     * <p><b>隔离策略</b>：由 {@code agent.memory.isolation} 控制——
     * {@code session}（默认）只召回当前会话写入的记忆，避免多用户部署下
     * A 用户的提问召回 B 用户写入的记忆；{@code global} 退回跨会话全局召回（仅单用户部署）。
     * 隔离检索先在 Milvus 侧放大召回（×{@link #SESSION_FILTER_RECALL_FACTOR}，
     * 上限 {@link #MAX_SESSION_FILTER_CANDIDATES} 条），再按 {@code metadata.sessionId} 过滤，
     * 避免过滤后条数不足。</p>
     *
     * <p><b>本次加固（修复"偶发 Connection reset 拖慢整条主链路"）</b>：
     * <ol>
     *   <li><b>失败熔断</b>：一次检索失败后进入冷却期（{@code agent.memory.fail-cooldown-ms}，默认 60s），
     *       冷却期内直接跳过。否则按 {@code OpenAiEmbeddingModel} 的 {@code maxRetries=3} + 60s 超时，
     *       一次失败最长阻塞 3×60s，并每次请求都向不可用端点重试、刷屏 RetryUtils 告警。</li>
     *   <li><b>并发许可限时获取</b>：由 {@code acquire()} 改为 {@code tryAcquire}，
     *       拿不到许可就跳过，不再为一次记忆检索无限排队（原写法在端点卡死时会占满 2 个许可）。</li>
     *   <li><b>空结果与脏数据容错</b>：{@code matches()} 判空；单条文档时间戳缺失/非法只置空其时间字段、仍保留内容；只有元数据或文本段为空这类真正不可用的条目才跳过，
     *       都不再让整批检索因一条脏数据全部落空。</li>
     *   <li><b>总开关</b>：{@code agent.memory.enabled=false} 时完全不检索。</li>
     * </ol>
     */
    public List<MemoryDocument> retrieveRelevantMemories(String sessionId, String query, int maxResults) {
        String mode = isolation == null ? "session" : isolation.toLowerCase();
        Long uid = UserContext.getUserId();
        String tenantId = UserContext.getTenantId();

        String requiredSessionId = null;
        String requiredUserId = null;
        String requiredTenantId = null;
        switch (mode) {
            case "user" -> {
                if (uid == null) {
                    // 取不到用户身份时宁可不召回，避免跨用户泄露
                    return List.of();
                }
                requiredUserId = String.valueOf(uid);
                requiredTenantId = tenantId;
            }
            case "tenant" -> {
                if (tenantId == null || tenantId.isBlank()) {
                    return List.of();
                }
                requiredTenantId = tenantId;
            }
            case "global" -> {
                // 不限
            }
            default -> requiredSessionId = sessionId;
        }

        boolean hasFilter = requiredSessionId != null || requiredUserId != null || requiredTenantId != null;
        int candidateSize = hasFilter
                ? Math.min(Math.max(maxResults * SESSION_FILTER_RECALL_FACTOR, maxResults), MAX_SESSION_FILTER_CANDIDATES)
                : maxResults;
        List<MemoryDocument> docs = doRetrieve(query, candidateSize,
                requiredSessionId, requiredUserId, requiredTenantId);
        return docs.size() <= maxResults ? docs : List.copyOf(docs.subList(0, maxResults));
    }

    /**
     * 全局检索（旧行为）：不带任何归属过滤，多用户部署会跨用户召回。
     *
     * @deprecated 主链路已改用 {@link #retrieveRelevantMemories(String, String, int)}；
     *             仅单用户场景或显式配置 {@code agent.memory.isolation=global} 时保留。
     */
    @Deprecated
    public List<MemoryDocument> retrieveRelevantMemories(String query, int maxResults) {
        return doRetrieve(query, maxResults, null, null, null);
    }

    /**
     * 实际检索流程（冷却、限流、容错、可选的归属过滤）。
     *
     * @param requiredSessionId 非空时只保留该会话写入的记忆
     * @param requiredUserId    非空时只保留该用户写入的记忆
     * @param requiredTenantId  非空时只保留该租户写入的记忆
     */
    private List<MemoryDocument> doRetrieve(String query, int maxResults,
                                            String requiredSessionId, String requiredUserId,
                                            String requiredTenantId) {
        if (!memoryEnabled) {
            log.debug("长期记忆已关闭，跳过检索");
            return List.of();
        }
        if (query == null || query.isBlank()) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        long cooldownUntil = failCooldownUntil.get();
        if (now < cooldownUntil) {
            log.debug("长期记忆检索处于失败冷却期，剩余 {}ms，跳过", cooldownUntil - now);
            return List.of();
        }

        boolean acquired;
        try {
            acquired = embeddingSemaphore.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
        if (!acquired) {
            log.debug("长期记忆检索未在 {}ms 内获取到并发许可，跳过", acquireTimeoutMs);
            return List.of();
        }

        try {
            Embedding queryEmbedding = embeddingModel.embed(query).content();

            MilvusV2EmbeddingSearchRequest searchRequest = MilvusV2EmbeddingSearchRequest.milvusBuilder()
                    .queryEmbedding(queryEmbedding)
                    .query(query)
                    .maxResults(maxResults)
                    .minScore(0.65)
                    .build();

            EmbeddingSearchResult<TextSegment> searchResult = embeddingStore.search(searchRequest);
            if (searchResult == null || searchResult.matches() == null || searchResult.matches().isEmpty()) {
                return List.of();
            }

            return searchResult.matches().stream()
                    .filter(Objects::nonNull)
                    .filter(m -> inScope(m, requiredSessionId, requiredUserId, requiredTenantId))
                    .map(this::toMemoryDocument)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());
        } catch (Exception e) {
            failCooldownUntil.set(System.currentTimeMillis() + failCooldownMs);
            log.error("检索长期记忆失败，{}ms 内不再重试: {}", failCooldownMs, e.toString());
            return List.of();
        } finally {
            embeddingSemaphore.release();
        }
    }

    private boolean inScope(EmbeddingMatch<TextSegment> match,
                            String requiredSessionId, String requiredUserId, String requiredTenantId) {
        TextSegment segment = match.embedded();
        if (segment == null || segment.metadata() == null) {
            return false;
        }
        Metadata meta = segment.metadata();
        if (requiredSessionId != null
                && !requiredSessionId.equals(meta.getString("sessionId"))) {
            return false;
        }
        if (requiredUserId != null
                && !requiredUserId.equals(meta.getString("userId"))) {
            return false;
        }
        if (requiredTenantId != null
                && !requiredTenantId.equals(meta.getString("tenantId"))) {
            return false;
        }
        return true;
    }

    /**
     * 把一条向量命中安全地转换为 {@link MemoryDocument}。
     *
     * <p>时间戳缺失/非法时只把 {@code timestamp} 置空、仍保留该条内容；只有文本段或元数据为空这类真正不可用的条目才返回 {@code null}，
     * 由调用方过滤掉——避免"一条脏数据拖垮整批结果"。
     */
    private MemoryDocument toMemoryDocument(EmbeddingMatch<TextSegment> match) {
        try {
            TextSegment segment = match.embedded();
            if (segment == null) {
                return null;
            }
            Metadata meta = segment.metadata();
            if (meta == null) {
                return null;
            }
            LocalDateTime time = null;
            String rawTs = meta.getString("timestamp");
            if (rawTs != null && !rawTs.isBlank()) {
                try {
                    time = LocalDateTime.parse(rawTs);
                } catch (DateTimeParseException ignored) {
                    // 时间戳非法不阻断该条内容的使用，仅置空
                }
            }
            return MemoryDocument.builder()
                    .content(segment.text())
                    .sessionId(meta.getString("sessionId"))
                    .role(meta.getString("role"))
                    .score(match.score())
                    .timestamp(time)
                    .build();
        } catch (Exception e) {
            log.warn("跳过一条无法解析的长期记忆: {}", e.getMessage());
            return null;
        }
    }

    //endregion

    //region 【D】清空会话记忆

    /**
     * 清空指定会话的长期记忆（Milvus metadata filter 删除）。
     */
    public boolean clearSessionMemories(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        return removeByFilter(MetadataFilterBuilder.metadataKey("sessionId").isEqualTo(sessionId),
                "session=" + sessionId);
    }

    /**
     * 清空当前用户的长期记忆（按 userId + tenantId 过滤）。
     */
    public boolean clearUserMemories() {
        Long uid = UserContext.getUserId();
        if (uid == null) return false;
        Filter filter = MetadataFilterBuilder.metadataKey("userId").isEqualTo(String.valueOf(uid));
        String tenantId = UserContext.getTenantId();
        if (tenantId != null && !tenantId.isBlank()) {
            filter = filter.and(MetadataFilterBuilder.metadataKey("tenantId").isEqualTo(tenantId));
        }
        return removeByFilter(filter, "user=" + uid);
    }

    private boolean removeByFilter(Filter filter, String scope) {
        try {
            embeddingStore.removeAll(filter);
            log.info("已清空长期记忆: {}", scope);
            return true;
        } catch (Exception e) {
            log.error("清空长期记忆失败: {}", scope, e);
            return false;
        }
    }

    //endregion

    //region 【E】工具方法

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    //endregion
}
