package com.zlh.aiagent;

import com.zlh.aiagent.data.code.RetrievedCode;
import com.zlh.aiagent.service.code.CodeRetrievalService;
import com.zlh.aiagent.service.code.HybridSearchService;
import dev.langchain4j.model.embedding.EmbeddingModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "RUN_RETRIEVAL_TEST", matches = "true")
@DisplayName("检索链路集成测试")
class RetrievalIntegrationTest {

    @Autowired
    private EmbeddingModel embeddingModel;

    @Autowired
    private CodeRetrievalService retrievalService;

    @Autowired
    private HybridSearchService hybridSearchService;

    @Test
    @DisplayName("Embedding 应输出 1024 维向量")
    void embeddingDimension() {
        var emb = embeddingModel.embed("用户登录").content();
        assertEquals(1024, emb.vector().length);
    }

    @Test
    @DisplayName("Milvus 应有数据")
    void collectionHasData() {
        long count = retrievalService.getCollectionCount();
        assertTrue(count > 0, "Milvus 为空，请先索引");
    }

    @Test
    @DisplayName("语义检索应返回结果")
    void semanticSearch() {
        List<RetrievedCode> results = retrievalService.search("用户", 5, null, 0.3);
        assertFalse(results.isEmpty());
    }

    @Test
    @DisplayName("混合检索应返回结果")
    void hybridSearch() {
        List<RetrievedCode> results = hybridSearchService.hybridSearch("用户", 5);
        assertNotNull(results);
    }
}