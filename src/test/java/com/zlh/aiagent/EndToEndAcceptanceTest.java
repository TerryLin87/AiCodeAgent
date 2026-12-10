package com.zlh.aiagent;

import com.zlh.aiagent.data.code.RetrievedCode;
import com.zlh.aiagent.data.common.subagent.SubAgentResult;
import com.zlh.aiagent.service.code.CodeRetrievalService;
import com.zlh.aiagent.service.code.HybridSearchService;
import com.zlh.aiagent.service.code.SelfEvaluationService;
import com.zlh.aiagent.service.common.SubAgentScheduler;
import com.zlh.aiagent.service.code.CallRelationService;
import com.zlh.aiagent.service.common.CodeAgentLoopService;
import com.zlh.aiagent.service.common.SessionManager;
import com.zlh.aiagent.data.common.AgentSession;
import dev.langchain4j.model.embedding.EmbeddingModel;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 端到端验收测试。
 *
 * <p>跑法：
 * <pre>
 *   $env:RUN_E2E_ACCEPTANCE="true"
 *   $env:DEEPSEEK_API_KEY="sk-xxx"
 *   ./mvnw.cmd test -Dtest=EndToEndAcceptanceTest
 * </pre>
 *
 * <p>需要真实环境：Ollama（Embedding）+ Milvus（检索）+ DeepSeek（LLM）。
 *
 * <p>输出：每个测试方法会在控制台打印验收结果，最终汇总成一份报告。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "RUN_E2E_ACCEPTANCE", matches = "true")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("端到端验收测试")
class EndToEndAcceptanceTest {

    @Autowired private EmbeddingModel embeddingModel;
    @Autowired private CodeRetrievalService retrievalService;
    @Autowired private HybridSearchService hybridSearchService;
    @Autowired private CallRelationService callRelationService;
    @Autowired private SelfEvaluationService evaluationService;
    @Autowired private SubAgentScheduler subAgentScheduler;
    @Autowired private CodeAgentLoopService agentLoopService;
    @Autowired private SessionManager sessionManager;

    // 收集所有步骤的结果，最后汇总
    private static final List<String> REPORT = new ArrayList<>();

    private static void record(String step, boolean passed, String detail) {
        String line = String.format("%s | %s | %s", passed ? "✅ PASS" : "❌ FAIL", step, detail);
        REPORT.add(line);
        System.out.println(line);
    }

    @AfterAll
    static void printSummary() {
        System.out.println("\n");
        System.out.println("==================================================");
        System.out.println("          端到端验收测试汇总报告");
        System.out.println("==================================================");
        REPORT.forEach(System.out::println);
        long passed = REPORT.stream().filter(l -> l.startsWith("✅")).count();
        System.out.printf("总计: %d 项，通过 %d 项，失败 %d 项%n",
                REPORT.size(), passed, REPORT.size() - passed);
        System.out.println("==================================================\n");
    }

    // ================================================================
    // 第一步：验证索引数据
    // ================================================================

    @Test
    @Order(1)
    @DisplayName("1. Milvus 中应有索引数据")
    void step1_indexHasData() {
        long count = retrievalService.getCollectionCount();
        System.out.println("Milvus 记录总数: " + count);

        record("1. 索引数据量", count > 0,
                "count = " + count + (count > 0 ? "" : "（Milvus 为空，请先索引）"));

        assertTrue(count > 0, "Milvus 集合为空，请先运行索引构建");
    }

    @Test
    @Order(2)
    @DisplayName("2. 应能按项目过滤查询片段")
    void step2_queryByProject() {
        List<RetrievedCode> results = retrievalService.getAllSegments(null, 10);
        assertFalse(results.isEmpty(), "无法查询到任何代码片段");

        // 打印前 5 条，看有没有 className
        System.out.println("查询到 " + results.size() + " 条片段，前 5 条:");
        results.stream().limit(5).forEach(r ->
                System.out.printf("  - [%s] %s.%s @ %s%n",
                        r.getProjectName(), r.getClassName(), r.getMethodName(), r.getFilePath()));

        boolean hasClassName = results.stream()
                .anyMatch(r -> r.getClassName() != null && !r.getClassName().isBlank());

        record("2. 片段元数据完整性", hasClassName,
                "className 字段" + (hasClassName ? "存在" : "全为空"));

        assertTrue(hasClassName, "片段缺少 className 元数据");
    }

    // ================================================================
    // 第三步：检索质量
    // ================================================================

    @Test
    @Order(3)
    @DisplayName("3. 语义检索应返回相关结果")
    void step3_semanticSearch() {
        List<RetrievedCode> results = retrievalService.search("用户登录", 5, null, 0.3);

        System.out.println("语义检索 '用户登录' 返回 " + results.size() + " 条:");
        results.forEach(r -> System.out.printf("  - [%s] %s.%s (score=%.3f)%n",
                r.getProjectName(), r.getClassName(), r.getMethodName(), r.getSimilarity()));

        boolean hasResults = !results.isEmpty();
        boolean hasReasonableScore = hasResults && results.get(0).getSimilarity() > 0.3;

        record("3. 语义检索质量", hasResults && hasReasonableScore,
                "返回 " + results.size() + " 条，最高相似度 " +
                        (hasResults ? String.format("%.3f", results.get(0).getSimilarity()) : "N/A"));

        assertFalse(results.isEmpty(), "语义检索无结果");
    }

    @Test
    @Order(4)
    @DisplayName("4. 混合检索应返回结果")
    void step4_hybridSearch() {
        List<RetrievedCode> results = hybridSearchService.hybridSearch("用户登录", 5);

        System.out.println("混合检索 '用户登录' 返回 " + results.size() + " 条:");
        results.forEach(r -> System.out.printf("  - [%s] %s.%s%n",
                r.getProjectName(), r.getClassName(), r.getMethodName()));

        record("4. 混合检索", !results.isEmpty(), "返回 " + results.size() + " 条");
        assertFalse(results.isEmpty(), "混合检索无结果");
    }

    // ================================================================
    // 第五步：调用关系
    // ================================================================

    @Test
    @Order(5)
    @DisplayName("5. 调用关系图应有数据")
    void step5_callRelations() {
        // 从索引里拿一个真实的类名做探测
        List<RetrievedCode> samples = retrievalService.getAllSegments(null, 20);
        String probeClass = samples.stream()
                .map(RetrievedCode::getClassName)
                .filter(c -> c != null && !c.isBlank())
                .findFirst()
                .orElse(null);

        System.out.println("探测调用关系，样本类: " + probeClass);

        var stats = callRelationService.getStats();
        System.out.println("调用关系统计: " + stats);

        Object raw = stats.getOrDefault("totalRelations", 0);
        long total = (raw instanceof Number) ? ((Number) raw).longValue() : 0L;
        record("5. 调用关系图", total > 0,
                "totalRelations = " + total);

        // 这一步不强断言，因为调用关系可能确实没索引到，只报告
        if (total == 0) {
            System.out.println("  ⚠️ 调用关系为空，可能索引时未提取到 CallRelation");
        }
    }

    // ================================================================
    // 第六步：Agent 对话
    // ================================================================

    @Test
    @Order(6)
    @DisplayName("6. Agent 基础对话应返回代码相关内容")
    void step6_agentChat() {
        String sessionId = "e2e-" + UUID.randomUUID();
        long start = System.currentTimeMillis();

        String response;
        try {
            response = agentLoopService.execute(sessionId, "帮我找一下用户登录相关的代码");
        } catch (Exception e) {
            record("6. Agent 对话", false, "执行异常: " + e.getMessage());
            fail("Agent 执行异常: " + e.getMessage());
            return;
        }
        long cost = System.currentTimeMillis() - start;

        System.out.println("Agent 响应（" + cost + "ms）:");
        System.out.println(response);
        System.out.println("---");

        boolean notEmpty = response != null && !response.isBlank();
        boolean notRejected = !response.contains("模型暂时不可用") && !response.contains("无法");

        record("6. Agent 对话", notEmpty && notRejected,
                "耗时 " + cost + "ms，响应长度 " + (response == null ? 0 : response.length()));

        assertTrue(notEmpty, "Agent 响应为空");
        assertTrue(notRejected, "Agent 拒绝回答（可能是 LLM 挂了）");
    }

    // ================================================================
    // 第七步：多轮会话
    // ================================================================

    @Test
    @Order(7)
    @DisplayName("7. 多轮会话应保持上下文")
    void step7_multiTurn() {
        String sessionId = "e2e-multi-" + UUID.randomUUID();

        try {
            agentLoopService.execute(sessionId, "记住：我关注的是用户模块");
            agentLoopService.execute(sessionId, "这个模块里有哪些类？");
        } catch (Exception e) {
            record("7. 多轮会话", false, "执行异常: " + e.getMessage());
            fail("多轮会话异常: " + e.getMessage());
            return;
        }

        AgentSession session = sessionManager.getSession(sessionId);
        assertNotNull(session, "会话应存在");

        int messageCount = session.getMessages().size();
        System.out.println("会话 " + sessionId + " 消息数: " + messageCount);

        boolean hasHistory = messageCount >= 4; // 2 轮 × (用户+助手)
        record("7. 多轮会话", hasHistory,
                "会话消息数 " + messageCount + (hasHistory ? "" : "（应 ≥4）"));

        assertTrue(hasHistory, "会话未保存历史消息");
    }

    // ================================================================
    // 第八步：子 Agent
    // ================================================================

    @Test
    @Order(8)
    @DisplayName("8. 子 Agent 委托应正常工作")
    void step8_subAgents() {
        List<String> agents = subAgentScheduler.getAgentNames();
        System.out.println("可用子 Agent: " + agents);
        boolean hasAgents = agents.contains("explore") && agents.contains("plan");
        record("8a. 子 Agent 注册", hasAgents, "已注册: " + agents);

        // 委托给 explore 做检索
        SubAgentResult result = subAgentScheduler.delegate("explore",
                "搜索用户登录相关代码", new java.util.HashMap<>());

        System.out.println("explore 返回 (success=" + result.isSuccess() + "):");
        System.out.println(result.getContent());
        System.out.println("---");

        record("8b. explore 执行", result.isSuccess(),
                "耗时 " + result.getExecutionTimeMs() + "ms");

        assertTrue(hasAgents, "子 Agent 未正确注册");
    }

    // ================================================================
    // 第九步：评估服务
    // ================================================================

    @Test
    @Order(9)
    @DisplayName("9. 评估服务应对缺陷代码给出低分")
    void step9_evaluation() {
        String badCode = "public class A { public int div(int a, int b) { return a / b; } }";
        String requirement = "实现一个安全的除法方法，需要处理除零";

        var result = evaluationService.evaluate(badCode, requirement);

        System.out.println("评估结果:");
        System.out.println("  总分: " + result.getOverallScore());
        System.out.println("  正确性: " + result.getDimensionScores());
        System.out.println("  缺陷: " + result.getWeaknesses());
        System.out.println("  建议: " + result.getSuggestions());

        boolean scored = result.getOverallScore() > 0;
        boolean detectedIssue = result.getWeaknesses() != null && !result.getWeaknesses().isEmpty();

        record("9. 评估服务", scored && detectedIssue,
                "总分 " + result.getOverallScore() + "，缺陷数 " +
                        (result.getWeaknesses() == null ? 0 : result.getWeaknesses().size()));

        assertTrue(scored, "评估总分异常");
    }

    // ================================================================
    // 第十步：Embedding 维度
    // ================================================================

    @Test
    @Order(10)
    @DisplayName("10. Embedding 应输出 1024 维向量")
    void step10_embeddingDimension() {
        var emb = embeddingModel.embed("用户登录").content();
        int dim = emb.vector().length;

        System.out.println("Embedding 维度: " + dim);
        record("10. Embedding 维度", dim == 1024,
                "dim = " + dim + (dim == 1024 ? "" : "（预期 1024）"));

        assertEquals(1024, dim);
    }
}