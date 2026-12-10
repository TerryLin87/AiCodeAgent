package com.zlh.aiagent.config;

import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.openai.OpenAiEmbeddingModel;
import dev.langchain4j.store.embedding.milvus.v2.MilvusV2EmbeddingStore;
import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import java.time.Duration;

@Configuration
public class ChromaDbConfig {
    @Value("${embedding.baseurl}")
    private String baseUrl;

    @Value("${embedding.key}")
    private String apiKey;

    @Value("${embedding.modelname}")
    private String modelName;

    @Value("${agent.milvus.uri}")
    private String milvusUrl;

    @Value("${agent.milvus.token}")
    private String milvusToken;

    @Bean
    @Lazy
    public EmbeddingModel embeddingModel() {
//        OllamaEmbeddingModel.OllamaEmbeddingModelBuilder httpClientBuilder = OllamaEmbeddingModel.builder()
//                .baseUrl("http://localhost:11434")
//                .timeout(Duration.ofSeconds(600))
//                .modelName("qwen3-embedding:0.6b")
//                .maxRetries(3);
//        return httpClientBuilder.build();

        return OpenAiEmbeddingModel.builder()
                .baseUrl(baseUrl)          // 关键：指向硅基流动的 /v1 地址
                .apiKey(apiKey)            // 硅基流动控制台生成的 API Key
                .modelName(modelName)
                .timeout(Duration.ofSeconds(60))
                .maxRetries(3)
                .logRequests(false)        // embedding 响应很大，关掉日志避免刷屏
                .logResponses(false)
                .build();
    }

    @Bean
    @Lazy
    public MilvusV2EmbeddingStore milvusEmbeddingStore() {
        return MilvusV2EmbeddingStore.builder()
                .uri(milvusUrl)
                .collectionName("bf_novel_code")
//                .port(19530)
                .token(milvusToken)
                .dimension(1024)//向量维度 需要跟embedding维度一致
                .searchMode(MilvusV2EmbeddingStore.SearchMode.HYBRID)   // 开启混合检索
                .sparseMode(MilvusV2EmbeddingStore.MilvusSparseMode.BM25) // 用 Milvus 内置 BM25
                .build();
    }

    @Bean
    @Lazy
    public MilvusClientV2 milvusEmbeddingClient() {
        return new MilvusClientV2(
                ConnectConfig.builder()
                        .uri(milvusUrl)
                        .token(milvusToken)
                        .build());
    }

    // ==================== 聊天记忆向量库 ====================

    @Bean
    @Lazy
    public MilvusV2EmbeddingStore chatMemoryStore() {
        return MilvusV2EmbeddingStore.builder()
                .uri(milvusUrl)
//                .port(19530)
                .token(milvusToken)
                .collectionName("chat_memory")
                .dimension(1024)
                .searchMode(MilvusV2EmbeddingStore.SearchMode.HYBRID)   // 开启混合检索
                .sparseMode(MilvusV2EmbeddingStore.MilvusSparseMode.BM25) // 用 Milvus 内置 BM25
                .build();
    }

    @Bean
    @Lazy
    public MilvusV2EmbeddingStore lawContractEmbeddingStore() {
        return MilvusV2EmbeddingStore.builder()
                .uri(milvusUrl)
                .collectionName("law_contract_kb")
//                .port(19530)
                .token(milvusToken)
                .dimension(1024)//向量维度 需要跟embedding维度一致
                .searchMode(MilvusV2EmbeddingStore.SearchMode.HYBRID)   // 开启混合检索
                .sparseMode(MilvusV2EmbeddingStore.MilvusSparseMode.BM25) // 用 Milvus 内置 BM25
                .build();
    }

    @Bean
    @Lazy
    public MilvusV2EmbeddingStore lawCaseEmbeddingStore() {
        return MilvusV2EmbeddingStore.builder()
                .uri(milvusUrl)
                .collectionName("law_case_kb")
//                .port(19530)
                .token(milvusToken)
                .dimension(1024)//向量维度 需要跟embedding维度一致
                .searchMode(MilvusV2EmbeddingStore.SearchMode.HYBRID)   // 开启混合检索
                .sparseMode(MilvusV2EmbeddingStore.MilvusSparseMode.BM25) // 用 Milvus 内置 BM25
                .build();
    }

    @Bean
    @Lazy
    public MilvusV2EmbeddingStore knowledgeEmbeddingStore() {
        return MilvusV2EmbeddingStore.builder()
                .uri(milvusUrl)
                .token(milvusToken)
                .collectionName("firm_knowledge_kb")
                .dimension(1024)
                .searchMode(MilvusV2EmbeddingStore.SearchMode.HYBRID)
                .sparseMode(MilvusV2EmbeddingStore.MilvusSparseMode.BM25)
                .build();
    }

    @Bean
    @Lazy
    public MilvusV2EmbeddingStore lawCaseVectorStore() {
        return MilvusV2EmbeddingStore.builder()
                .uri(milvusUrl)
                .collectionName("law_case_kb")
                .token(milvusToken)
                .dimension(1024)
                .searchMode(MilvusV2EmbeddingStore.SearchMode.VECTOR)   // 纯向量检索，用于与混合检索做对比调试
                .build();
    }
}
