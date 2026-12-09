package com.zlh.aiagent.service.law.source;

import com.zlh.aiagent.config.LawApiProperties;
import com.zlh.aiagent.data.law.LawQuery;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.instances.ILawDataSource;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.milvus.v2.MilvusV2EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.milvus.v2.MilvusV2EmbeddingStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 本地向量库数据源。
 *
 * <p>把原 {@code LawRetrievalService} 里的 Milvus 混合检索（稠密向量 + BM25 文本路，
 * 由 Milvus 侧做 RRF 融合）原样封装成 {@link ILawDataSource}：
 * 只负责“召回”，不再做条号 / 法名加权重排——重排统一由聚合器负责，
 * 以保证“只有本地一个源时结果与改造前一致”。</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "agent.domain.name", havingValue = "law")
public class LocalMilvusLawSource implements ILawDataSource {

    @Autowired
    @Qualifier("lawCaseEmbeddingStore")
    private MilvusV2EmbeddingStore lawCaseEmbeddingStore;

    @Autowired
    private EmbeddingModel embeddingModel;

    @Autowired
    private LawApiProperties props;

    /** 扩召回倍数与上限：与原实现保持一致。 */
    private static final int EXPAND_FACTOR = 6;
    private static final int MAX_FETCH_K = 30;

    @Override
    public String name() {
        return props.getLocalName();
    }

    @Override
    public boolean enabled() {
        return props.isLocalMilvus();
    }

    @Override
    public List<RetrievedClause> search(LawQuery query) {
        if (query == null || query.getKeyword() == null || query.getKeyword().isBlank()) {
            return List.of();
        }
        String keyword = query.getKeyword();
        int topK = query.getTopK() > 0 ? query.getTopK() : 5;
        double floor = query.getMinScore() != null ? query.getMinScore() : 0.4;

        // 扩池对所有查询生效：候选池太小的话，RRF 融合前靠后但在另一路靠前的切片根本没机会进来。
        int fetchK = Math.min(Math.max(topK, topK * EXPAND_FACTOR), MAX_FETCH_K);
        double searchFloor = query.isBroadSearch() ? Math.max(floor - 0.15, 0.2) : floor;

        Embedding emb = embeddingModel.embed(keyword).content();
        MilvusV2EmbeddingSearchRequest req = MilvusV2EmbeddingSearchRequest.milvusBuilder()
                .queryEmbedding(emb)   // 稠密向量，走向量路
                .query(keyword)        // 原始文本，走 BM25 路
                .maxResults(fetchK)
                .minScore(searchFloor)
                .build();

        EmbeddingSearchResult<TextSegment> result;
        try {
            result = lawCaseEmbeddingStore.search(req);
        } catch (Exception e) {
            // BM25 稀疏路异常（例如历史数据含非法 UTF-8 导致查询节点序列化失败）时，
            // 不要让整次检索失败：退回纯稠密向量召回，保住语义检索可用性。
            log.warn("本地混合检索失败，降级为稠密向量检索: {}", e.getMessage());
            MilvusV2EmbeddingSearchRequest denseReq = MilvusV2EmbeddingSearchRequest.milvusBuilder()
                    .queryEmbedding(emb)
                    .maxResults(fetchK)
                    .minScore(searchFloor)
                    .build();
            result = lawCaseEmbeddingStore.search(denseReq);
        }

        return result.matches().stream()
                .map(m -> {
                    Metadata meta = m.embedded().metadata();
                    return new RetrievedClause(
                            m.embedded().text(),
                            meta.getString("lawName"),
                            meta.getString("articleNo"),
                            meta.getString("chapter"),
                            meta.getString("sourceUrl"),
                            m.score(),
                            meta.getString("docType"),
                            meta.getString("effectiveDate"),
                            meta.getString("effectiveDateType"),
                            meta.getString("validityStatus"),
                            meta.getString("documentType"),
                            meta.getString("practiceArea")
                    );
                })
                .toList();
    }
}
