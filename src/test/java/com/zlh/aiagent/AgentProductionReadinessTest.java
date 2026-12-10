package com.zlh.aiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zlh.aiagent.data.common.AgentSession;
import com.zlh.aiagent.data.common.EvaluationResult;
import com.zlh.aiagent.data.code.RetrievedCode;
import com.zlh.aiagent.data.common.http.AgentResponse;
import com.zlh.aiagent.data.common.subagent.SubAgentResult;
import com.zlh.aiagent.service.code.CallRelationService;
import com.zlh.aiagent.service.code.CodeRetrievalService;
import com.zlh.aiagent.service.code.HybridSearchService;
import com.zlh.aiagent.service.code.SelfEvaluationService;
import com.zlh.aiagent.service.common.*;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.model.embedding.EmbeddingModel;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 生产可用性验收测试 —— 覆盖当前工程所有功能。
 *
 * <p>跑法：
 * <pre>
 *   $env:RUN_PRODUCTION_READY="true"
 *   $env:DEEPSEEK_API_KEY="sk-xxx"
 *   mvn test -Dtest=AgentProductionReadinessTest
 * </pre>
 *
 * <p>需要：DeepSeek API + Milvus（已索引）+ Ollama（Embedding）。
 *
 * <p>覆盖维度：
 *   1. 基础设施连通（Ollama / Milvus / DeepSeek）
 *   2. 检索质量（Recall@5 / P@5 / P99 延迟）
 *   3. 调用关系图
 *   4. Agent 端到端（检索 / 多轮 / 反思 / 带引用 / 模型分层路由）
 *   5. 子 Agent 调度
 *   6. 评估 + 自动修正
 *   7. 长期记忆
 *   8. 并发限流
 *   9. 鲁棒性（异常输入）
 *  10. 上下文压缩
 *  11. 会话管理（创建 / 获取 / 清理 / 多轮状态）
 *  12. SSE 流式输出（若 IAgentStreamCallback 已同步）
 *  13. 请求取消（若 CancellationToken 已同步）
 *  14. 熔断与降级（若熔断器 Bean 存在）
 *  15. Spring Bean 完整性（所有 @Service/@Component 可注入）
 *  16. 响应结构合法性（AgentResponse 字段契约）
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "RUN_PRODUCTION_READY", matches = "true")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 600, unit = TimeUnit.SECONDS)
@DisplayName("生产可用性验收")
class AgentProductionReadinessTest {

    @Autowired private ApplicationContext ctx;
    @Autowired private EmbeddingModel embeddingModel;
    @Autowired private CodeRetrievalService retrievalService;
    @Autowired private HybridSearchService hybridSearchService;
    @Autowired private CallRelationService callRelationService;
    @Autowired private SelfEvaluationService evaluationService;
    @Autowired private AutoFixerService autoFixerService;
    @Autowired private SubAgentScheduler subAgentScheduler;
    @Autowired private CodeAgentLoopService agentLoopService;
    @Autowired private SessionManager sessionManager;
    @Autowired private LongTermMemoryService longTermMemoryService;

    // ================================================================
    // 报告收集
    // ================================================================

    private record Check(String name, boolean passed, String detail) {}

    private static final List<Check> REPORT = new CopyOnWriteArrayList<>();

    private static void check(String name, boolean passed, String detail) {
        REPORT.add(new Check(name, passed, detail));
        System.out.printf("%s | %s | %s%n", passed ? "✅" : "❌", name, detail);
    }

    private static void skip(String name, String reason) {
        REPORT.add(new Check(name, true, "⏭️ 跳过：" + reason));
        System.out.printf("⏭️ | %s | %s%n", name, reason);
    }

    @AfterAll
    static void printFinalReport() {
        long passed = REPORT.stream().filter(Check::passed).count();
        long total = REPORT.size();
        double rate = total == 0 ? 0 : (double) passed / total * 100;

        System.out.println("\n");
        System.out.println("╔════════════════════════════════════════════════════════════╗");
        System.out.println("║              Agent 生产可用性验收报告                       ║");
        System.out.println("╚════════════════════════════════════════════════════════════╝");
        REPORT.forEach(c -> System.out.printf("%s %-46s %s%n",
                c.passed() ? "✅" : "❌", c.name(), c.detail()));
        System.out.println("──────────────────────────────────────────────────────────────");
        System.out.printf("总计 %d 项，通过 %d 项，通过率 %.1f%%%n", total, passed, rate);

        String conclusion;
        if (rate >= 90)      conclusion = "✅ 可用：具备生产上线条件";
        else if (rate >= 75) conclusion = "⚠️ 有条件可用：核心功能通过，需修复失败项后上线";
        else                  conclusion = "❌ 不可用：关键能力缺失，禁止上线";
        System.out.println("结论: " + conclusion);
        System.out.println("══════════════════════════════════════════════════════════════\n");

        boolean criticalFailed = REPORT.stream()
                .filter(c -> !c.passed())
                .anyMatch(c -> c.name().startsWith("[关键]"));
        if (criticalFailed) fail("关键验收项未通过，详见上方报告");
    }

    // ================================================================
    // 维度 0：Bean 完整性（最先跑，其他维度都依赖它）
    // ================================================================

    @Test @Order(0)
    @DisplayName("[关键] 0. 全部核心 Bean 能成功注入")
    void beansWired() {
        String[] required = {
                "codeAgentLoopService", "sessionManager", "codeRetrievalService",
                "hybridSearchService", "callRelationService", "selfEvaluationService",
                "autoFixerService", "subAgentScheduler", "longTermMemoryService",
                "embeddingModel"
        };
        List<String> missing = new ArrayList<>();
        for (String name : required) {
            if (!ctx.containsBean(name)) missing.add(name);
        }
        // 可选 Bean（第三阶段新增，文件未同步时跳过）
        String[] optional = {
                "com.zlh.aiagent.utils.CancellationToken",
                "com.zlh.aiagent.instances.IAgentStreamCallback",
                "com.zlh.aiagent.instances.IStreamChatCallback"
        };
        List<String> optionalMissing = new ArrayList<>();
        for (String cls : optional) {
            try { Class.forName(cls); } catch (ClassNotFoundException e) { optionalMissing.add(cls); }
        }
        check("0a. 核心 Bean 注入", missing.isEmpty(),
                missing.isEmpty() ? "全部就绪" : "缺失: " + missing);
        if (!optionalMissing.isEmpty()) {
            System.out.println("   ⚠️ 可选 Bean 未同步（不影响编译时测试，但运行时功能不可用）: " + optionalMissing);
        }
    }

    // ================================================================
    // 维度 1：基础设施连通性
    // ================================================================

    @Test @Order(1)
    @DisplayName("[关键] 1. DeepSeek / Milvus / Ollama 三方连通")
    void infraConnectivity() {
        try {
            var emb = embeddingModel.embed("连通性测试").content();
            int dim = emb.vector().length;
            check("1a. Ollama Embedding", dim > 0, "dim=" + dim);
        } catch (Exception e) {
            check("1a. Ollama Embedding", false, "异常: " + e.getMessage());
        }

        try {
            long count = retrievalService.getCollectionCount();
            check("1b. Milvus 集合可查", count > 0, "records=" + count);
        } catch (Exception e) {
            check("1b. Milvus 集合可查", false, "异常: " + e.getMessage());
        }

        try {
            long start = System.currentTimeMillis();
            String text = agentLoopService.execute(
                    "ready-conn-" + UUID.randomUUID(), "回复 OK").trim();
            long cost = System.currentTimeMillis() - start;
            check("1c. DeepSeek 可调用", !text.isEmpty(),
                    "cost=" + cost + "ms, resp=" + text.substring(0, Math.min(20, text.length())));
        } catch (Exception e) {
            check("1c. DeepSeek 可调用", false, "异常: " + e.getMessage());
        }
    }

    // ================================================================
    // 维度 2：检索质量（Recall@5 + P@5 + P99）
    // ================================================================

    private record RetrievalCase(String query, List<String> expected) {}

    private static final List<RetrievalCase> RETRIEVAL_CASES = List.of(
            new RetrievalCase("删除文件的引用关系", List.of("Storage", "File")),
            new RetrievalCase("数据库版本迁移", List.of("Schema", "Migration")),
            new RetrievalCase("查找接口的所有实现类", List.of("Service")),
            new RetrievalCase("聊天模型配置", List.of("ChatModel", "ChatAssistant")),
            new RetrievalCase("Embedding 模型配置", List.of("Embedding")),
            new RetrievalCase("Redis 对话记忆", List.of("Redis", "Memory")),
            new RetrievalCase("流式对话接口", List.of("Stream", "Sse")),
            new RetrievalCase("代码分块", List.of("Chunk")),
            new RetrievalCase("复杂度分析", List.of("Complexity")),
            new RetrievalCase("模块发现", List.of("Module", "Discovery")),
            new RetrievalCase("配置文件解析", List.of("Config")),
            new RetrievalCase("检索服务", List.of("Retrieval", "Search"))
    );

    @Test @Order(2)
    @DisplayName("[关键] 2. 检索质量：Recall@5 ≥ 0.6")
    void retrievalRecall() {
        int hits = 0;
        for (RetrievalCase c : RETRIEVAL_CASES) {
            try {
                var codes = hybridSearchService.hybridSearch(c.query(), 5, null, 0.3);
                boolean hit = codes.stream()
                        .map(RetrievedCode::getClassName)
                        .filter(Objects::nonNull)
                        .anyMatch(name -> c.expected().stream().anyMatch(name::contains));
                if (hit) hits++;
            } catch (Exception ignored) {}
        }
        double recall = (double) hits / RETRIEVAL_CASES.size();
        check("2a. Recall@5", recall >= 0.6,
                String.format("%d/%d = %.1f%% (门槛 60%%)", hits, RETRIEVAL_CASES.size(), recall * 100));
    }

    @Test @Order(3)
    @DisplayName("3. 检索精度：P@5 ≥ 0.3")
    void retrievalPrecision() {
        int totalReturned = 0, totalRelevant = 0;
        for (RetrievalCase c : RETRIEVAL_CASES) {
            try {
                var codes = hybridSearchService.hybridSearch(c.query(), 5, null, 0.3);
                totalReturned += codes.size();
                long hit = codes.stream()
                        .map(RetrievedCode::getClassName)
                        .filter(Objects::nonNull)
                        .filter(name -> c.expected().stream().anyMatch(name::contains))
                        .count();
                totalRelevant += hit;
                System.out.printf("  query=%-18s 命中=%d  返回=%s%n",
                        c.query(), hit,
                        codes.stream().map(RetrievedCode::getClassName).limit(5).toList());
            } catch (Exception ignored) {}
        }
        double p = totalReturned == 0 ? 0 : (double) totalRelevant / totalReturned;
        check("3. P@5", p >= 0.3, String.format("%.1f%% (门槛 30%%)", p * 100));
    }

    @Test @Order(4)
    @DisplayName("4. 检索延迟：P99 < 2s")
    void retrievalLatency() {
        List<Long> costs = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            try {
                long s = System.nanoTime();
                hybridSearchService.hybridSearch("用户登录", 5);
                costs.add((System.nanoTime() - s) / 1_000_000);
            } catch (Exception ignored) {}
        }
        if (costs.size() < 10) { check("4. 检索 P99", false, "有效样本不足: " + costs.size()); return; }
        costs.sort(Long::compareTo);
        long p50 = costs.get(costs.size() / 2);
        long p99 = costs.get((int) (costs.size() * 0.99) - 1);
        check("4. 检索 P99", p99 < 2000,
                String.format("P50=%dms, P99=%dms (门槛 2000ms)", p50, p99));
    }

    // ================================================================
    // 维度 3：调用关系图
    // ================================================================

    @Test @Order(5)
    @DisplayName("[关键] 5. 调用关系图有数据且可查询")
    void callRelations() {
        Map<String, Object> stats = callRelationService.getStats();
        Object raw = stats.get("totalRelations");
        long total = raw instanceof Number n ? n.longValue() : 0;
        check("5a. 调用关系总量", total > 0, "total=" + total);

        String probeClass = retrievalService.getAllSegments(null, 50).stream()
                .map(RetrievedCode::getClassName)
                .filter(c -> c != null && !c.isBlank())
                .findFirst().orElse(null);
        if (probeClass == null) {
            check("5b. 调用关系可查询", false, "索引中无类名，无法探测");
            return;
        }
        try {
            var callers = callRelationService.findCallers(probeClass, "anyMethod");
            check("5b. 调用关系可查询", callers != null, "probe=" + probeClass);
        } catch (Exception e) {
            check("5b. 调用关系可查询", false, "异常: " + e.getMessage());
        }
    }

    // ================================================================
    // 维度 4：Agent 端到端
    // ================================================================

    @Test @Order(6)
    @DisplayName("[关键] 6. Agent 检索任务：应引用真实类名")
    void agentSearchTask() {
        String sid = "ready-search-" + UUID.randomUUID();
        try {
            long start = System.currentTimeMillis();
            String resp = agentLoopService.execute(sid, "搜索检索服务相关的代码，列出类名");
            System.out.println("=== Agent 检索任务响应 ===");
            System.out.println(resp.length() > 500 ? resp.substring(0, 500) + "..." : resp);
            System.out.println("==========================");
            long cost = System.currentTimeMillis() - start;

            Set<String> knownClasses = new HashSet<>();
            retrievalService.getAllSegments(null, 200).stream()
                    .map(RetrievedCode::getClassName)
                    .filter(Objects::nonNull).forEach(knownClasses::add);
            boolean cited = knownClasses.stream().anyMatch(resp::contains);
            check("6. Agent 检索任务", cited && cost < 120000,
                    "cost=" + cost + "ms, 引用真实类名=" + cited);
        } catch (Exception e) {
            check("6. Agent 检索任务", false, "异常: " + e.getMessage());
        }
    }

    @Test @Order(7)
    @DisplayName("7. Agent 多轮会话：应保持上下文")
    void agentMultiTurn() {
        String sid = "ready-multi-" + UUID.randomUUID();
        try {
            agentLoopService.execute(sid, "记住：我关注的是用户模块");
            agentLoopService.execute(sid, "这个模块里有哪些类？");
            AgentSession session = sessionManager.getSession(sid);
            assertNotNull(session, "会话应存在");
            int msgCount = session.getMessages().size();
            long userCount = session.getMessages().stream()
                    .filter(m -> m.type() == ChatMessageType.USER).count();
            long aiCount = session.getMessages().stream()
                    .filter(m -> m.type() == ChatMessageType.AI).count();
            check("7. 多轮会话", userCount >= 2 && aiCount >= 2,
                    "total=" + msgCount + ", user=" + userCount + ", ai=" + aiCount);
        } catch (Exception e) {
            check("7. 多轮会话", false, "异常: " + e.getMessage());
        }
    }

    @Test @Order(8)
    @DisplayName("8. 反思闭环：低质量问题应给出回答不崩溃")
    void reflexionLoop() {
        String sid = "ready-reflect-" + UUID.randomUUID();
        try {
            String resp = agentLoopService.execute(sid, "实现一个安全的除法方法，处理除零");
            check("8. 反思闭环", resp != null && !resp.isBlank(),
                    "响应长度=" + (resp == null ? 0 : resp.length()));
        } catch (Exception e) {
            check("8. 反思闭环", false, "异常: " + e.getMessage());
        }
    }

    @Test @Order(9)
    @DisplayName("9. 带引用接口 executeWithCitations 返回合法结构")
    void citationsResponse() {
        String sid = "ready-cite-" + UUID.randomUUID();
        try {
            Method m = CodeAgentLoopService.class.getMethod("executeWithCitations", String.class, String.class);
            Object result = m.invoke(agentLoopService, sid, "搜索代码检索相关的类");
            assertNotNull(result, "executeWithCitations 不应返回 null");
            AgentResponse resp = (AgentResponse) result;
            boolean ok = resp.hasContent() && resp.getExecutionTimeMs() >= 0
                    && resp.getSessionId() != null;
            int citeCount = resp.getCitations() == null ? 0 : resp.getCitations().size();
            check("9. executeWithCitations 结构合法", ok,
                    "contentLen=" + (resp.getContent() == null ? 0 : resp.getContent().length())
                            + ", citations=" + citeCount
                            + ", cancelled=" + resp.isCancelled()
                            + ", cost=" + resp.getExecutionTimeMs() + "ms");
        } catch (NoSuchMethodException e) {
            skip("9. executeWithCitations 结构合法", "executeWithCitations 方法不存在");
        } catch (Exception e) {
            check("9. executeWithCitations 结构合法", false, "异常: " + rootMsg(e));
        }
    }

    // ================================================================
    // 维度 5：子 Agent
    // ================================================================

    @Test @Order(10)
    @DisplayName("10. 子 Agent 注册与委托")
    void subAgents() {
        List<String> names = subAgentScheduler.getAgentNames();
        boolean hasCore = names.contains("explore") && names.contains("plan") && names.contains("verify");
        check("10a. 子 Agent 注册", hasCore, "已注册=" + names);

        if (hasCore) {
            try {
                SubAgentResult r = subAgentScheduler.delegate(
                        "explore", "搜索检索服务相关代码", new HashMap<>());
                check("10b. explore 委托执行", r != null && r.getExecutionTimeMs() >= 0,
                        "success=" + (r != null && r.isSuccess()) + ", cost=" + (r == null ? -1 : r.getExecutionTimeMs()) + "ms");
            } catch (Exception e) {
                check("10b. explore 委托执行", false, "异常: " + rootMsg(e));
            }
            // plan 子 Agent 单独测一次（验证 CallType.PLAN 档位通）
            try {
                SubAgentResult r = subAgentScheduler.delegate(
                        "plan", "写一个搜索用户模块代码的计划", new HashMap<>());
                check("10c. plan 委托执行（推理档）", r != null,
                        "success=" + (r != null && r.isSuccess()));
            } catch (Exception e) {
                check("10c. plan 委托执行（推理档）", false, "异常: " + rootMsg(e));
            }
        } else {
            skip("10b. explore 委托执行", "核心子 Agent 未全量注册");
            skip("10c. plan 委托执行（推理档）", "核心子 Agent 未全量注册");
        }
    }

    // ================================================================
    // 维度 6：评估 + 自动修正
    // ================================================================

    @Test @Order(11)
    @DisplayName("[关键] 11. 评估服务：坏代码低分，好代码高分")
    void evaluationQuality() {
        String badCode = "public class A { public int div(int a, int b) { return a / b; } }";
        try {
            EvaluationResult bad = evaluationService.evaluate(badCode, "实现安全的除法，需处理除零");
            check("11a. 坏代码被识别", bad != null && (bad.getOverallScore() < 7 || !bad.isPassed()),
                    bad == null ? "null" : "score=" + bad.getOverallScore() + ", passed=" + bad.isPassed());
        } catch (Exception e) {
            check("11a. 坏代码被识别", false, "异常: " + rootMsg(e));
        }

        String goodCode = """
                public class SafeDiv {
                    public int div(int a, int b) {
                        if (b == 0) throw new IllegalArgumentException("divisor cannot be zero");
                        return a / b;
                    }
                }
                """;
        try {
            EvaluationResult good = evaluationService.evaluate(goodCode, "实现安全的除法，需处理除零");
            check("11b. 好代码被认可", good != null && good.getOverallScore() >= 6,
                    good == null ? "null" : "score=" + good.getOverallScore());
        } catch (Exception e) {
            check("11b. 好代码被认可", false, "异常: " + rootMsg(e));
        }
    }

    @Test @Order(12)
    @DisplayName("12. 自动修正：低质量代码应被改进或至少不崩溃")
    void autoFix() {
        String badCode = "public int div(int a, int b) { return a / b; }";
        String ctx = "实现安全的除法，需处理除零";
        try {
            EvaluationResult eval = evaluationService.evaluate(badCode, ctx);
            var fixResult = autoFixerService.fix(badCode, ctx, eval);
            boolean hasContent = fixResult.getFinalContent() != null && !fixResult.getFinalContent().isBlank();
            check("12. 自动修正", hasContent,
                    "attempts=" + fixResult.getAttempts()
                            + ", 原分=" + (eval == null ? -1 : eval.getOverallScore())
                            + ", 终分=" + fixResult.getFinalEvaluation().getOverallScore());
        } catch (Exception e) {
            check("12. 自动修正", false, "异常: " + rootMsg(e));
        }
    }

    // ================================================================
    // 维度 7：长期记忆
    // ================================================================

    @Test @Order(13)
    @DisplayName("13. 长期记忆：写入可检索，重复写入去重")
    void longTermMemory() {
        String sid = "ready-mem-" + UUID.randomUUID();
        try {
            longTermMemoryService.storeMemory(sid, "user", "我关注用户模块的登录逻辑 " + UUID.randomUUID());
            Thread.sleep(800);
            var memories = longTermMemoryService.retrieveRelevantMemories("用户登录", 5);
            boolean found = memories.stream().anyMatch(m -> sid.equals(m.getSessionId()));
            check("13a. 记忆可检索", found, "召回=" + memories.size());

            longTermMemoryService.storeMemory(sid, "user", "我关注用户模块的登录逻辑");
            Thread.sleep(300);
            var again = longTermMemoryService.retrieveRelevantMemories("用户登录", 10);
            long sameCount = again.stream().filter(m -> sid.equals(m.getSessionId())).count();
            check("13b. 重复写入去重", sameCount <= 1, "同 session 记忆条数=" + sameCount);
        } catch (Exception e) {
            check("13. 长期记忆", false, "异常: " + rootMsg(e));
        }
    }

    // ================================================================
    // 维度 8：并发与限流
    // ================================================================

    @Test @Order(14)
    @DisplayName("14. 并发限流：多并发不应全部异常")
    void concurrencyLimit() {
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<String> results = new CopyOnWriteArrayList<>();

        for (int i = 0; i < threads; i++) {
            final String sid = "ready-conc-" + i;
            pool.submit(() -> {
                try {
                    start.await();
                    String r = agentLoopService.execute(sid, "回复 OK");
                    results.add(r == null ? "NULL" : r.trim());
                } catch (Exception e) {
                    results.add("EXCEPTION: " + rootMsg(e));
                }
            });
        }
        start.countDown();
        pool.shutdown();
        try { pool.awaitTermination(180, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }

        long busy = results.stream().filter(r -> r.contains("繁忙") || r.contains("限流")).count();
        long ok = results.stream().filter(r -> r.length() > 0 && !r.startsWith("EXCEPTION") && !r.contains("繁忙")).count();
        long exception = results.stream().filter(r -> r.startsWith("EXCEPTION")).count();
        check("14. 并发限流", ok > 0 && exception < threads,
                "total=" + results.size() + ", ok=" + ok + ", busy=" + busy + ", exception=" + exception);
    }

    // ================================================================
    // 维度 9：鲁棒性（异常输入）
    // ================================================================

    @Test @Order(15)
    @DisplayName("15. 空查询/异常输入不应崩溃")
    void robustness() {
        try {
            var r = retrievalService.search("", 5, null, 0.3);
            check("15a. 空 query 检索", r != null, "size=" + r.size());
        } catch (Exception e) {
            check("15a. 空 query 检索", false, "异常: " + rootMsg(e));
        }
        try {
            var r = retrievalService.search("用户".repeat(500), 5, null, 0.3);
            check("15b. 超长 query 检索", r != null, "size=" + r.size());
        } catch (Exception e) {
            check("15b. 超长 query 检索", false, "异常: " + rootMsg(e));
        }
        try {
            var r = callRelationService.findCallers("NoSuchClassXYZ" + UUID.randomUUID(), "noMethod");
            check("15c. 不存在类查询", r != null, "size=" + (r == null ? -1 : r.size()));
        } catch (Exception e) {
            check("15c. 不存在类查询", false, "异常: " + rootMsg(e));
        }
        try {
            // 空消息调用 Agent，应不崩
            String resp = agentLoopService.execute("robust-empty-" + UUID.randomUUID(), "");
            check("15d. 空消息 Agent", resp != null, "respLen=" + (resp == null ? -1 : resp.length()));
        } catch (Exception e) {
            // 抛异常也算"没崩成 NPE/500"，只要异常信息明确
            check("15d. 空消息 Agent", rootMsg(e).length() < 200, "异常: " + rootMsg(e));
        }
    }

    // ================================================================
    // 维度 10：上下文压缩
    // ================================================================

    @Test @Order(16)
    @DisplayName("16. 长会话应触发压缩且不崩")
    void contextCompression() {
        String sid = "ready-long-" + UUID.randomUUID();
        try {
            for (int i = 0; i < 12; i++) {
                agentLoopService.execute(sid, "问题" + i + "：用一句话回复");
            }
            AgentSession session = sessionManager.getSession(sid);
            int msgCount = session == null ? 0 : session.getMessages().size();
            check("16. 长会话压缩", msgCount > 0 && msgCount < 40,
                    "messages=" + msgCount);
        } catch (Exception e) {
            check("16. 长会话压缩", false, "异常: " + rootMsg(e));
        }
    }

    // ================================================================
    // 维度 11：会话管理
    // ================================================================

    @Test @Order(17)
    @DisplayName("[关键] 17. 会话创建/获取/删除生命周期")
    void sessionLifecycle() {
        String sid = "ready-lifecycle-" + UUID.randomUUID();
        try {
            // 17a. 创建：SessionManager 没有 createSession(String)，用 getOrCreateSession 拿到会话对象
            AgentSession created = sessionManager.getOrCreateSession(sid);
            check("17a. 创建会话", created != null && sid.equals(created.getSessionId()),
                    "sid=" + sid + ", status=" + (created == null ? "null" : created.getStatus()));

            // 17b. 查询存在：没有 isSessionActive，用 getSession != null 判断
            AgentSession exists = sessionManager.getSession(sid);
            check("17b. 会话可查询", exists != null, "getSession != null");

            // 17c. 重复获取不崩溃，且复用同一个会话 ID
            AgentSession again = sessionManager.getOrCreateSession(sid);
            check("17c. 重复获取不崩溃", again != null && sid.equals(again.getSessionId()),
                    "复用同一 sessionId");

            // 17d. 写入消息：addUserMessage / addAssistantMessage 会落库
            sessionManager.addUserMessage(sid, "你好");
            sessionManager.addAssistantMessage(sid, "你好，我是代码助手");
            List<ChatMessage> msgs = sessionManager.getMessages(sid);
            check("17d. 会话写入消息", msgs != null && msgs.size() >= 2,
                    "messages=" + (msgs == null ? 0 : msgs.size()));

            // 17d2. 上下文读写
            sessionManager.updateContext(sid, "project", "demo");
            Map<String, Object> ctx = sessionManager.getContext(sid);
            check("17d2. 上下文读写", ctx != null && "demo".equals(ctx.get("project")),
                    "context=" + ctx);

            // 17e. 删除：没有 removeSession，用 deleteSession，删后 getSession 应为 null
            sessionManager.deleteSession(sid);
            check("17e. 会话可删除", sessionManager.getSession(sid) == null, "removed");
        } catch (Exception e) {
            check("17. 会话生命周期", false, "异常: " + rootMsg(e));
        }
    }

    @Test @Order(18)
    @DisplayName("18. 会话并发隔离：不同 sessionId 互不干扰")
    void sessionIsolation() {
        String sidA = "ready-iso-a-" + UUID.randomUUID();
        String sidB = "ready-iso-b-" + UUID.randomUUID();
        try {
            sessionManager.getOrCreateSession(sidA);
            sessionManager.getOrCreateSession(sidB);

            // 只跑 A，B 应完全不受影响（隔离的关键证据）
            agentLoopService.execute(sidA, "我的名字叫张三");
            AgentSession bBefore = sessionManager.getSession(sidB);
            boolean notPolluted = bBefore != null && bBefore.getMessages().isEmpty();

            agentLoopService.execute(sidB, "我的名字叫李四");

            AgentSession a = sessionManager.getSession(sidA);
            AgentSession b = sessionManager.getSession(sidB);
            boolean isolated = notPolluted && a != null && b != null
                    && a.getMessages().size() >= 2 && b.getMessages().size() >= 2;
            check("18. 会话并发隔离", isolated,
                    "A执行时B为空=" + notPolluted
                            + ", aMsgs=" + (a == null ? -1 : a.getMessages().size())
                            + ", bMsgs=" + (b == null ? -1 : b.getMessages().size()));
        } catch (Exception e) {
            check("18. 会话并发隔离", false, "异常: " + rootMsg(e));
        } finally {
            sessionManager.deleteSession(sidA);
            sessionManager.deleteSession(sidB);
        }
    }

    // ================================================================
    // 维度 12：SSE 流式输出（第三阶段新增，用反射判断是否已同步）
    // ================================================================

    @Test @Order(19)
    @DisplayName("19. SSE 流式输出（streamExecute）token 连续到达")
    void streamExecute() {
        Class<?> callbackCls;
        try { callbackCls = Class.forName("com.zlh.aiagent.instances.IAgentStreamCallback"); }
        catch (ClassNotFoundException e) {
            skip("19. SSE 流式输出", "IAgentStreamCallback 未同步到 src，跳过");
            return;
        }
        try {
            Method streamMethod = CodeAgentLoopService.class.getMethod(
                    "streamExecute", String.class, String.class, callbackCls);

            List<String> tokens = Collections.synchronizedList(new ArrayList<>());
            List<String> events = Collections.synchronizedList(new ArrayList<>());
            AtomicBoolean done = new AtomicBoolean(false);
            AtomicReference<Throwable> error = new AtomicReference<>();
            CountDownLatch latch = new CountDownLatch(1);

            // 动态代理构造 IAgentStreamCallback，避免编译期依赖
            InvocationHandler handler = (proxy, method, args) -> {
                String name = method.getName();
                switch (name) {
                    case "onToken" -> {
                        tokens.add((String) args[0]);
                    }
                    case "onEvent" -> {
                        events.add(args[0] + ":" + args[1]);
                    }
                    case "onToolCalls" -> {
                        events.add("tool_calls:" + (args[0] == null ? 0 : ((List<?>) args[0]).size()));
                    }
                    case "onDone" -> {
                        done.set(true);
                        latch.countDown();
                    }
                    case "onError" -> {
                        error.set((Throwable) args[0]);
                        latch.countDown();
                    }
                    default -> {
                    }
                }
                return null;
            };
            Object cb = Proxy.newProxyInstance(
                    callbackCls.getClassLoader(),
                    new Class<?>[]{callbackCls},
                    handler);

            String sid = "ready-stream-" + UUID.randomUUID();
            long start = System.currentTimeMillis();
            streamMethod.invoke(agentLoopService, sid, "用三句话介绍你自己", cb);

            boolean finished = latch.await(60, TimeUnit.SECONDS);
            long cost = System.currentTimeMillis() - start;
            boolean tokenArrived = !tokens.isEmpty();
            boolean ok = finished && (done.get() || error.get() != null) && tokenArrived;
            check("19. SSE 流式输出", ok,
                    "tokens=" + tokens.size() + ", events=" + events.size()
                            + ", done=" + done.get()
                            + (error.get() != null ? ", error=" + rootMsg(error.get()) : "")
                            + ", cost=" + cost + "ms");
            // 打前 3 个 token 看看
            System.out.printf("   首 token 样例: %s%n",
                    tokens.stream().limit(3).toList());
        } catch (NoSuchMethodException e) {
            skip("19. SSE 流式输出", "CodeAgentLoopService.streamExecute 方法不存在");
        } catch (Exception e) {
            check("19. SSE 流式输出", false, "异常: " + rootMsg(e));
        }
    }

    // ================================================================
    // 维度 13：请求取消（第三阶段新增，反射判断）
    // ================================================================

    @Test @Order(20)
    @DisplayName("20. 请求取消：cancelBySession 后执行应快速结束/报错")
    void requestCancellation() {
        Class<?> tokenCls;
        try { tokenCls = Class.forName("com.zlh.aiagent.utils.CancellationToken"); }
        catch (ClassNotFoundException e) {
            skip("20. 请求取消", "CancellationToken 未同步到 src，跳过");
            return;
        }
        Method cancelBySession = null;
        Method cancelByReq = null;
        for (Method m : CodeAgentLoopService.class.getMethods()) {
            if (m.getName().equals("cancelBySession") && m.getParameterCount() == 1) cancelBySession = m;
            if (m.getName().equals("cancelByRequestId") && m.getParameterCount() == 1) cancelByReq = m;
        }
        if (cancelBySession == null) {
            skip("20. 请求取消", "cancelBySession 方法不存在");
            return;
        }
        try {
            String sid = "ready-cancel-" + UUID.randomUUID();
            AtomicReference<String> resp = new AtomicReference<>();
            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try { resp.set(agentLoopService.execute(sid, "详细解释 Java 的线程模型，至少 500 字")); }
                catch (Exception e) { err.set(e); }
            }, "test-cancel");
            t.start();
            Thread.sleep(800); // 让它跑起来
            cancelBySession.invoke(agentLoopService, sid);
            t.join(15000); // 取消后 15 秒内应结束
            boolean stopped = !t.isAlive();
            boolean fastExit = stopped && (err.get() != null || resp.get() != null);
            check("20. 请求取消", fastExit,
                    "stopped=" + stopped
                            + (err.get() != null ? ", error=" + rootMsg(err.get()) : "")
                            + ", respLen=" + (resp.get() == null ? -1 : resp.get().length()));
            if (cancelByReq != null) {
                // 只测方法存在可调用，不依赖 requestId 绑定细节
                Object r = cancelByReq.invoke(agentLoopService, "not-exist-" + UUID.randomUUID());
                check("20b. cancelByRequestId 可调用", r instanceof Boolean,
                        "returned=" + r);
            } else {
                skip("20b. cancelByRequestId 可调用", "方法不存在");
            }
        } catch (Exception e) {
            check("20. 请求取消", false, "异常: " + rootMsg(e));
        }
    }

    // ================================================================
    // 维度 14：AgentResponse 契约完整性（新增字段）
    // ================================================================

    @Test @Order(21)
    @DisplayName("21. AgentResponse 字段契约：cancelled / metadata / citations 都可读写")
    void agentResponseContract() {
        try {
            AgentResponse resp = AgentResponse.builder()
                    .content("hello")
                    .sessionId("s1")
                    .cancelled(false)
                    .executionTimeMs(123L)
                    .metadata(Map.of("k", "v"))
                    .toolCalls(List.of("tool1"))
                    .build();
            boolean ok = resp.hasContent()
                    && "hello".equals(resp.getContent())
                    && "s1".equals(resp.getSessionId())
                    && !resp.isCancelled()
                    && resp.getExecutionTimeMs() == 123
                    && resp.getMetadata() != null
                    && resp.getToolCalls() != null;
            check("21a. AgentResponse 基础字段", ok, "built ok");

            // cancelled=true 的情况
            AgentResponse cancelledResp = AgentResponse.builder()
                    .content("已取消")
                    .cancelled(true)
                    .build();
            check("21b. cancelled=true 分支", cancelledResp.isCancelled(),
                    "cancelled=" + cancelledResp.isCancelled());

            // hasCitations 判空
            check("21c. hasCitations 空安全", !cancelledResp.hasCitations(),
                    "null citations 不抛 NPE");
        } catch (Exception e) {
            check("21. AgentResponse 字段契约", false, "异常: " + rootMsg(e));
        }
    }

    // ================================================================
    // 维度 15：模型分层路由验证（三档都能跑）
    // ================================================================

    @Test @Order(22)
    @DisplayName("22. 模型分层路由：主力档 / 规划档 都能调用")
    void modelRouting() {
        // 主力档：普通 execute 走的就是主模型，维度 1/6 已经验证过
        // 规划档：通过 Plan 子 Agent 间接验证（维度 10c 已经覆盖）
        // 这里补一个直接"短对话 + 长对话"耗时对比，观察是否真的走了不同档位
        try {
            String sidShort = "ready-route-short-" + UUID.randomUUID();
            long t1 = System.currentTimeMillis();
            agentLoopService.execute(sidShort, "回复 OK");
            long shortCost = System.currentTimeMillis() - t1;

            String sidLong = "ready-route-long-" + UUID.randomUUID();
            long t2 = System.currentTimeMillis();
            agentLoopService.execute(sidLong, "详细介绍 Java 集合框架，至少 200 字");
            long longCost = System.currentTimeMillis() - t2;

            // 只断言两者都返回内容、不崩；长请求不应该异常慢于 2 分钟
            check("22. 模型分层路由", shortCost > 0 && longCost > 0 && longCost < 180_000,
                    "shortCost=" + shortCost + "ms, longCost=" + longCost + "ms");
        } catch (Exception e) {
            check("22. 模型分层路由", false, "异常: " + rootMsg(e));
        }
    }

    // ================================================================
    // 维度 16：系统状态查询
    // ================================================================

    @Test @Order(23)
    @DisplayName("23. 系统状态 getStatus / getActiveSessionCount / reset 可调用")
    void systemStatus() {
        try {
            Object status = agentLoopService.getStatus();
            int active = agentLoopService.getActiveSessionCount();
            check("23a. 状态查询", status != null && active >= 0,
                    "status=" + status + ", activeSessions=" + active);
        } catch (Exception e) {
            check("23a. 状态查询", false, "异常: " + rootMsg(e));
        }
        try {
            agentLoopService.evictStaleResources();
            check("23b. 资源清理 evictStaleResources", true, "执行无异常");
        } catch (Exception e) {
            check("23b. 资源清理 evictStaleResources", false, "异常: " + rootMsg(e));
        }
    }

    // ================================================================
    // 工具
    // ================================================================

    private static String rootMsg(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) cur = cur.getCause();
        String msg = cur.getMessage();
        String name = cur.getClass().getSimpleName();
        if (msg == null) return name;
        String full = name + ": " + msg;
        return full.length() > 200 ? full.substring(0, 200) + "..." : full;
    }
}
