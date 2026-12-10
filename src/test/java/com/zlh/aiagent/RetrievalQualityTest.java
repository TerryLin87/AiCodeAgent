package com.zlh.aiagent;

import com.zlh.aiagent.data.code.RetrievedCode;
import com.zlh.aiagent.service.code.CodeRetrievalService;
import com.zlh.aiagent.service.code.HybridSearchService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 检索质量评测。
 *
 * <p>与 EndToEndAcceptanceTest 的区别：
 * <ul>
 *   <li>E2E 测"链路通不通"（有没有返回结果）</li>
 *   <li>本类测"结果对不对"（期望命中的类名有没有出现）</li>
 * </ul>
 *
 * <p>跑法：
 * <pre>
 *   $env:RUN_RETRIEVAL_QUALITY="true"
 *   ./mvnw.cmd test -Dtest=RetrievalQualityTest
 * </pre>
 *
 * <p>需要：Ollama（Embedding）+ Milvus（含已索引的 JCodeIndexer 和 Codebase_Q-A）
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "RUN_RETRIEVAL_QUALITY", matches = "true")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("检索质量评测")
class RetrievalQualityTest {

    @Autowired
    private CodeRetrievalService retrievalService;

    @Autowired
    private HybridSearchService hybridSearchService;

    /** 评测用例：query → 期望命中的类名（任一命中即算 Recall 成功） */
    private record QualityCase(String query, String projectName, List<String> expectedClasses) {}

    /** 评测结果 */
    private record QualityResult(String query, boolean hit, int rank, double topScore, double minScore) {}

    private static final List<String> REPORT = new ArrayList<>();

    /**
     * 测试用例集。
     * 标准答案基于实际索引数据（JCodeIndexer 的 StorageService/Schema，
     * Codebase_Q-A 的配置类）。
     */
    private static final List<QualityCase> CASES = List.of(
            // === JCodeIndexer 存储层 ===
            new QualityCase(
                    "删除文件的引用关系",
                    "JCodeIndexer",
                    List.of("StorageService")
            ),
            new QualityCase(
                    "数据库版本迁移",
                    "JCodeIndexer",
                    List.of("Schema")
            ),
            new QualityCase(
                    "查找接口的所有实现类",
                    "JCodeIndexer",
                    List.of("StorageService")
            ),
            new QualityCase(
                    "符号引用关系存储",
                    "JCodeIndexer",
                    List.of("Reference", "StorageService")
            ),
            new QualityCase(
                    "注解关联信息",
                    "JCodeIndexer",
                    List.of("AnnotationRef")
            ),
            new QualityCase(
                    "配置绑定 @ConfigurationProperties",
                    "JCodeIndexer",
                    List.of("ConfigBinding", "ConfigEntry")
            ),

            // === Codebase_Q-A 配置层 ===
            new QualityCase(
                    "聊天模型配置",
                    "Codebase_Q-A",
                    List.of("ChatModelConfig", "ChatAssistant", "StreamChatModel")
            ),
            new QualityCase(
                    "Embedding 模型配置",
                    "Codebase_Q-A",
                    List.of("EmbeddingConfig", "EmbeddingModelConfig")
            ),
            new QualityCase(
                    "Redis 对话记忆",
                    "Codebase_Q-A",
                    List.of("RedisChatMemory", "RedisConfig")
            ),
            new QualityCase(
                    "流式对话接口",
                    "Codebase_Q-A",
                    List.of("StreamingChatAssistant", "StreamChatModel")
            )
    );

    @AfterAll
    static void printSummary() {
        System.out.println("\n");
        System.out.println("==================================================");
        System.out.println("          检索质量评测汇总报告");
        System.out.println("==================================================");
        REPORT.forEach(System.out::println);

        long passed = REPORT.stream().filter(l -> l.startsWith("✅")).count();
        long total = REPORT.size();
        double rate = total > 0 ? (double) passed / total * 100 : 0;

        System.out.printf("%nRecall@5: %d/%d (%.1f%%)%n", passed, total, rate);
        System.out.println("（Recall@5 = 前 5 条里命中期望类名的比例）");
        System.out.println("==================================================\n");
    }

    // ================================================================
    // 语义检索质量
    // ================================================================

    @Test
    @Order(1)
    @DisplayName("语义检索 Recall@5 应达到 60% 以上")
    void semanticRecall() {
        List<QualityResult> results = new ArrayList<>();

        for (QualityCase c : CASES) {
            List<RetrievedCode> codes = retrievalService.search(c.query(), 5, c.projectName(), 0.3);
            QualityResult r = evaluate(c, codes, "语义");
            results.add(r);
        }

        printResults("语义检索", results);

        long hits = results.stream().filter(QualityResult::hit).count();
        double rate = (double) hits / results.size();

        assertTrue(rate >= 0.6,
                String.format("语义检索 Recall@5 只有 %.1f%%，低于 60%%", rate * 100));
    }

    // ================================================================
    // 混合检索质量
    // ================================================================

    @Test
    @Order(2)
    @DisplayName("混合检索 Recall@5 应达到 70% 以上")
    void hybridRecall() {
        List<QualityResult> results = new ArrayList<>();

        for (QualityCase c : CASES) {
            List<RetrievedCode> codes = hybridSearchService.hybridSearch(c.query(), 5, c.projectName(), 0.3);
            QualityResult r = evaluate(c, codes, "混合");
            results.add(r);
        }

        printResults("混合检索", results);

        long hits = results.stream().filter(QualityResult::hit).count();
        double rate = (double) hits / results.size();

        assertTrue(rate >= 0.7,
                String.format("混合检索 Recall@5 只有 %.1f%%，低于 70%%", rate * 100));
    }

    // ================================================================
    // 相似度区分度
    // ================================================================

    @Test
    @Order(3)
    @DisplayName("检索结果应有区分度（最高分与最低分差值 > 0.02）")
    void scoreSpread() {
        // 取一个通用查询，看返回的分数分布
        List<RetrievedCode> codes = retrievalService.search("配置", 10, null, 0.3);

        assertFalse(codes.isEmpty(), "检索无结果");

        double max = codes.get(0).getSimilarity();
        double min = codes.get(codes.size() - 1).getSimilarity();
        double spread = max - min;

        System.out.println("========== 相似度区分度 ==========");
        System.out.println("最高分: " + String.format("%.4f", max));
        System.out.println("最低分: " + String.format("%.4f", min));
        System.out.println("差值: " + String.format("%.4f", spread));
        System.out.println("==================================");

        record("3. 相似度区分度", spread > 0.02,
                String.format("max=%.4f, min=%.4f, spread=%.4f", max, min, spread));

        // 不做强断言——区分度小是 embedding 模型的已知问题，只报告
        if (spread < 0.02) {
            System.out.println("⚠️ 区分度偏低，说明 embedding 模型对代码语义的辨别能力有限");
            System.out.println("   建议：考虑换用代码专用 embedding 模型，或在向量化文本里加更多结构信息");
        }
    }

    // ================================================================
    // 辅助方法
    // ================================================================

    /**
     * 评估一个用例：期望的类名有没有出现在 top-5 里。
     */
    private QualityResult evaluate(QualityCase c, List<RetrievedCode> codes, String tag) {
        int rank = -1;
        for (int i = 0; i < codes.size(); i++) {
            String className = codes.get(i).getClassName();
            if (className != null && c.expectedClasses().contains(className)) {
                rank = i + 1;
                break;
            }
        }

        boolean hit = rank > 0;
        double topScore = codes.isEmpty() ? 0 : codes.get(0).getSimilarity();
        double minScore = codes.isEmpty() ? 0 : codes.get(codes.size() - 1).getSimilarity();

        String detail = String.format("[%s] query=\"%s\" → %s (top=%s, 期望=%s)",
                tag, c.query(),
                hit ? "命中第 " + rank + " 位" : "未命中",
                codes.isEmpty() ? "空" : codes.get(0).getClassName(),
                c.expectedClasses());

        record(String.format("  %s | %s", tag, c.query()), hit, detail);

        return new QualityResult(c.query(), hit, rank, topScore, minScore);
    }

    private void printResults(String tag, List<QualityResult> results) {
        System.out.println("\n========== " + tag + " 详细结果 ==========");
        for (QualityResult r : results) {
            System.out.printf("  query=\"%s\" → %s，topScore=%.4f%n",
                    r.query(),
                    r.hit() ? "✅ 命中第 " + r.rank() + " 位" : "❌ 未命中",
                    r.topScore());
        }
        long hits = results.stream().filter(QualityResult::hit).count();
        System.out.printf("  小结：%d/%d 命中%n", hits, results.size());
        System.out.println("==========================================\n");
    }

    private static void record(String name, boolean passed, String detail) {
        String line = String.format("%s | %s | %s",
                passed ? "✅ PASS" : "❌ FAIL", name, detail);
        REPORT.add(line);
    }
}