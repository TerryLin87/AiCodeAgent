package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.entity.law.KnowledgeDoc;
import com.zlh.aiagent.jpa.law.KnowledgeDocRepository;
import com.zlh.aiagent.utils.TenantContext;
import com.zlh.aiagent.utils.UserContext;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.milvus.v2.MilvusV2EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.milvus.v2.MilvusV2EmbeddingStore;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

/**
 * 律所知识库：文档上传 → 解析 → 分块 → 向量化入 Milvus → 语义检索。
 * 所有读写按租户隔离，检索侧用元数据过滤兜底。
 */
@Slf4j
@Service
public class KnowledgeService {

    private static final Set<String> ALLOWED_EXTS = Set.of(".docx", ".pdf", ".txt", ".md");
    private static final long MAX_FILE_SIZE = 20L * 1024 * 1024;
    private static final int CHUNK_MAX_CHARS = 800;
    private static final int CHUNK_OVERLAP_CHARS = 120;
    private static final int EMBED_BATCH = 10;
    private static final double DEFAULT_MIN_SCORE = 0.35;

    @Autowired
    private KnowledgeDocRepository docRepository;

    @Autowired
    private KnowledgeTextChunker chunker;

    @Autowired
    private ContractDocumentClient documentClient;

    @Autowired
    private EmbeddingModel embeddingModel;

    @Autowired
    @Qualifier("knowledgeEmbeddingStore")
    private MilvusV2EmbeddingStore knowledgeStore;

    private final ExecutorService ingestExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "kb-ingest");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    public void shutdown() {
        ingestExecutor.shutdown();
    }

    // ==================== 上传 / 入库 ====================

    public Map<String, Object> upload(MultipartFile file, String title, String category) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("文件为空");
        }
        String originalName = file.getOriginalFilename();
        if (originalName == null || originalName.isBlank()) {
            throw new IllegalArgumentException("文件名缺失");
        }
        String lower = originalName.toLowerCase();
        if (ALLOWED_EXTS.stream().noneMatch(lower::endsWith)) {
            throw new IllegalArgumentException("仅支持 .docx / .pdf / .txt / .md");
        }
        if (file.getSize() > MAX_FILE_SIZE) {
            throw new IllegalArgumentException("文件不能超过 20MB");
        }

        String storedName;
        try {
            storedName = documentClient.upload(file.getBytes(), originalName);
        } catch (Exception e) {
            log.error("知识库文件保存失败: {}", originalName, e);
            throw new IllegalArgumentException("文件保存失败: " + e.getMessage());
        }

        String tenant = TenantContext.current();
        KnowledgeDoc doc = new KnowledgeDoc();
        doc.setTenantId(tenant);
        doc.setTitle(isBlank(title) ? stripExtension(originalName) : title.trim());
        doc.setCategory(isBlank(category) ? "OTHER" : category.trim());
        doc.setOriginalFileName(originalName);
        doc.setStoredName(storedName);
        doc.setContentType(file.getContentType());
        doc.setFileSize(file.getSize());
        doc.setStatus("PROCESSING");
        doc.setChunkCount(0);
        doc.setCreatedBy(UserContext.getUsername());
        doc.setCreatedAt(LocalDateTime.now());
        doc.setUpdatedAt(LocalDateTime.now());
        docRepository.save(doc);

        Long docId = doc.getId();
        ingestExecutor.submit(() -> ingest(docId, tenant));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("id", docId);
        result.put("status", "PROCESSING");
        return result;
    }

    /** 异步线程拿不到请求的 ThreadLocal，租户由调用线程显式传入 */
    void ingest(Long docId, String tenantId) {
        KnowledgeDoc doc = docRepository.findByIdAndTenantId(docId, tenantId).orElse(null);
        if (doc == null) {
            return;
        }
        try {
            String text = documentClient.readText(doc.getStoredName());
            List<String> chunks = chunker.chunk(text, CHUNK_MAX_CHARS, CHUNK_OVERLAP_CHARS);
            if (chunks.isEmpty()) {
                throw new IllegalStateException("解析结果为空，可能是扫描件或空文档");
            }
            removeVectors(docId, tenantId);

            int total = 0;
            for (int start = 0; start < chunks.size(); start += EMBED_BATCH) {
                int end = Math.min(start + EMBED_BATCH, chunks.size());
                List<String> ids = new ArrayList<>(end - start);
                List<TextSegment> segments = new ArrayList<>(end - start);
                for (int i = start; i < end; i++) {
                    Metadata metadata = Metadata.from(Map.of(
                            "tenantId", tenantId,
                            "docId", String.valueOf(docId),
                            "title", doc.getTitle(),
                            "category", doc.getCategory() == null ? "OTHER" : doc.getCategory(),
                            "chunkIndex", i));
                    segments.add(TextSegment.from(chunks.get(i), metadata));
                    ids.add(docId + "-" + i);
                }
                List<Embedding> embeddings = embeddingModel.embedAll(segments).content();
                knowledgeStore.addAll(ids, embeddings, segments);
                total += segments.size();
            }
            updateStatus(doc, "READY", total, null);
            log.info("知识库文档入库完成: docId={}, tenant={}, chunks={}", docId, tenantId, total);
        } catch (Exception e) {
            log.error("知识库文档入库失败: docId={}, tenant={}", docId, tenantId, e);
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            updateStatus(doc, "FAILED", 0, message.length() > 500 ? message.substring(0, 500) : message);
        }
    }

    public Map<String, Object> reindex(Long id) {
        KnowledgeDoc doc = requireDoc(id);
        doc.setStatus("PROCESSING");
        doc.setChunkCount(0);
        doc.setErrorMessage(null);
        doc.setUpdatedAt(LocalDateTime.now());
        docRepository.save(doc);
        ingestExecutor.submit(() -> ingest(doc.getId(), doc.getTenantId()));
        return Map.of("success", true, "status", "PROCESSING");
    }

    // ==================== 查询 / 检索 ====================

    public Map<String, Object> list(int page, int size, String keyword, String category) {
        int safePage = Math.max(0, page - 1);
        int safeSize = Math.min(Math.max(1, size), 100);
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "id"));
        Page<KnowledgeDoc> p = docRepository.search(
                TenantContext.current(), blankToNull(keyword), blankToNull(category), pageable);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", p.getTotalElements());
        result.put("page", page);
        result.put("size", safeSize);
        result.put("totalPages", p.getTotalPages());
        result.put("list", p.getContent());
        return result;
    }

    public KnowledgeDoc detail(Long id) {
        return docRepository.findByIdAndTenantId(id, TenantContext.current()).orElse(null);
    }

    public Map<String, Object> search(String query, int topK, double minScore) {
        if (isBlank(query)) {
            return Map.of("total", 0, "list", List.of());
        }
        String tenant = TenantContext.current();
        int k = Math.min(Math.max(1, topK), 20);
        double floor = minScore <= 0 ? DEFAULT_MIN_SCORE : Math.min(minScore, 1.0);

        Embedding queryEmbedding = embeddingModel.embed(query).content();
        Filter tenantFilter = metadataKey("tenantId").isEqualTo(tenant);

        // HYBRID 模式下稠密降级的请求必然被 store 拒绝，失败直接交给上层提示
        EmbeddingSearchResult<TextSegment> result = knowledgeStore.search(
                MilvusV2EmbeddingSearchRequest.milvusBuilder()
                        .queryEmbedding(queryEmbedding)
                        .query(query)
                        .maxResults(k)
                        .minScore(floor)
                        .filter(tenantFilter)
                        .build());

        List<Map<String, Object>> list = new ArrayList<>();
        for (EmbeddingMatch<TextSegment> match : result.matches()) {
            Metadata meta = match.embedded().metadata();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("docId", meta.getString("docId"));
            item.put("title", meta.getString("title"));
            item.put("category", meta.getString("category"));
            item.put("chunkIndex", meta.getInteger("chunkIndex"));
            item.put("snippet", match.embedded().text());
            item.put("score", Math.round(match.score() * 1000) / 1000.0);
            list.add(item);
        }
        return Map.of("total", list.size(), "list", list);
    }

    // ==================== 删除 / 下载 ====================

    public Map<String, Object> delete(Long id) {
        KnowledgeDoc doc = requireDoc(id);
        removeVectors(id, doc.getTenantId());
        docRepository.delete(doc);
        return Map.of("success", true);
    }

    public byte[] downloadOriginal(KnowledgeDoc doc) {
        try {
            return documentClient.downloadBytes(doc.getStoredName());
        } catch (Exception e) {
            log.error("下载知识库原文失败: docId={}", doc.getId(), e);
            return null;
        }
    }

    // ==================== 私有工具 ====================

    private KnowledgeDoc requireDoc(Long id) {
        return docRepository.findByIdAndTenantId(id, TenantContext.current())
                .orElseThrow(() -> new IllegalArgumentException("文档不存在: " + id));
    }

    private void updateStatus(KnowledgeDoc doc, String status, int chunkCount, String error) {
        doc.setStatus(status);
        doc.setChunkCount(chunkCount);
        doc.setErrorMessage(error);
        doc.setUpdatedAt(LocalDateTime.now());
        docRepository.save(doc);
    }

    /** collection 可能尚未创建（首次上传前），清理失败只告警不阻断 */
    private void removeVectors(Long docId, String tenantId) {
        try {
            knowledgeStore.removeAll(metadataKey("docId").isEqualTo(String.valueOf(docId))
                    .and(metadataKey("tenantId").isEqualTo(tenantId)));
        } catch (Exception e) {
            log.warn("清理知识库旧向量失败: docId={}, msg={}", docId, e.getMessage());
        }
    }

    private static String stripExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private static String blankToNull(String s) {
        return isBlank(s) ? null : s.trim();
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
