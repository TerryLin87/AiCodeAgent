package com.zlh.aiagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zlh.aiagent.data.common.Citation;
import com.zlh.aiagent.data.common.http.AgentResponse;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.service.common.CodeAgentLoopService;
import com.zlh.aiagent.service.common.SessionManager;
import com.zlh.aiagent.service.law.LawRetrievalService;
import dev.langchain4j.data.message.ChatMessage;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 律所法律问答 Agent 端到端评测（基于 law_contract_kb 的 1508 条法规）
 *
 * 运行方式：
 *   $env:RUN_PRODUCTION_READY="true"
 *   $env:DEEPSEEK_API_KEY="sk-xxx"
 *   mvn test -Dtest=LawAgentEvaluationTest
 *
 * 指标说明：
 *  - Recall@K          ：Top-K 结果中是否命中了目标法条
 *  - MRR               ：目标法条在返回结果中的平均排序倒数
 *  - CitationPrecision ：最终回答引用里有多少条是真实检索到的（抗幻觉）
 *  - HallucinationRate ：回答里引用了不存在的法条/条号的比例
 *  - RefusalAccuracy   ：知识库外问题的正确拒答率
 *  - Latency           ：P50/P95 延迟
 *  - AnswerCorrectness ：对标准答案的关键词命中（半自动化，需要人工复核）
 */
@Slf4j
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "RUN_PRODUCTION_READY", matches = "true")
public class LawAgentEvaluationTest {

    @Autowired(required = false)
    private LawRetrievalService lawRetrievalService;

    @Autowired(required = false)
    private CodeAgentLoopService agentLoopService;

    @Autowired(required = false)
    private SessionManager sessionManager;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // ========== 评测用例集 ==========
    // 每一条：query（律师/当事人的真实提问）、mustContainTitle（Top5 必须命中的法规名关键词）、forbiddenKeywords（回答里不能出现的关键词，用于抗幻觉检测）
    static List<EvalCase> cases = new ArrayList<>();

    @BeforeAll
    static void buildCases() {
        // ------- A. 刑事类 -------
        add("环境污染刑事犯罪的立案标准是什么？", "环境污染刑事案件", null);
        add("内幕交易罪怎么量刑？泄露内幕信息要判多少年？", "内幕交易", null);
        add("非法占用耕地多少亩构成犯罪？", "非法占用耕地", null);
        add("危害民航飞行安全会被追究什么刑事责任？", "危害民航飞行安全", null);
        add("刑事缺席审判程序适用哪些情形？", "刑事缺席审判", null);

        // ------- B. 民事侵权/赔偿 -------
        add("道路交通事故损害赔偿怎么计算？交强险先赔吗？", "道路交通事故损害赔偿", null);
        add("生态环境侵权能不能要惩罚性赔偿？什么条件下可以主张？", "生态环境侵权", "惩罚性赔偿");
        add("海洋生态环境损害赔偿的原告主体是谁？", "海洋生态环境损害赔偿", null);
        add("船舶油污损害赔偿的责任限制是多少？", "船舶油污损害赔偿", null);
        add("生态环境侵权民事诉讼里举证责任怎么分配？", "生态环境侵权民事诉讼证据", null);
        add("知识产权侵权什么情况适用惩罚性赔偿？", "侵害知识产权民事纠纷", "惩罚性赔偿");
        add("事业单位工作人员脱产读学历后违反服务期约定，单位能不能要违约金？", "服务期约定", null);
        add("森林资源民事纠纷里林地承包经营权怎么处理？", "森林资源民事纠纷", null);

        // ------- C. 行政类 -------
        add("行政诉讼的起诉期限是多久？超过了还能起诉吗？", "行政诉讼起诉期限", null);
        add("对行政复议决定不服，多久内可以起诉？", "行政复议法", null);
        add("行政法规制定要走什么程序？", "行政法规制定程序条例", null);
        add("市场监督管理所可以以自己名义作出行政处罚吗？", "市场监督管理所条例", null);

        // ------- D. 民生/劳动/住房 -------
        add("住房公积金能不能提取用来租房？什么条件？", "住房公积金管理条例", null);
        add("退役军人就业创业有哪些优待政策？", "退役军人就业创业促进条例", null);
        add("社会救助包括哪些类型？谁能申请低保？", "社会救助法", null);
        add("律师会见在押犯罪嫌疑人需要什么手续？", "律师法", null);
        add("监狱服刑人员符合什么条件可以减刑、假释？", "监狱法", null);

        // ------- E. 涉外/国家安全 -------
        add("反跨境腐败法对中国企业境外行贿怎么规定的？", "反跨境腐败法", null);
        add("外国法律不当域外管辖中国企业怎么办？有没有阻断立法？", "反外国不当域外管辖", null);
        add("出境入境管理中外国人非法就业怎么处罚？", "出境入境管理", null);
        add("企业对外投资需要履行什么审批或备案程序？", "对外投资", null);
        add("产业链供应链安全国家有什么保障措施？", "产业链供应链安全", null);

        // ------- F. 知产/科技/行业监管 -------
        add("集成电路布图设计专有权保护期多长？能不能反向工程？", "集成电路布图设计保护条例", null);
        add("快递延误、丢失、损毁赔偿标准是什么？", "快递暂行条例", null);
        add("碳排放权交易怎么进行？重点排放单位怎么确定？", "碳排放权交易管理暂行条例", null);
        add("消耗臭氧层物质进出口有什么管制？", "消耗臭氧层物质管理条例", null);
        add("城镇排水与污水处理设施的维护责任归谁？", "城镇排水与污水处理条例", null);
        add("地下水超采区能不能新增取水许可？", "地下水管理条例", null);
        add("民用建筑节能标准是强制的吗？不达标有什么处罚？", "民用建筑节能条例", null);
        add("南水北调工程的供水价格怎么定？", "南水北调工程供用水管理条例", null);
        add("进出口商品检验哪些是法定检验？", "进出口商品检验法实施条例", null);
        add("病原微生物实验室生物安全分几级？", "病原微生物实验室生物安全管理条例", null);
        add("矿产资源勘查开采需要什么许可证？", "矿产资源法实施条例", null);

        // ------- G. 易混淆/相似法律辨析（测重排与精排能力） -------
        add("生态环境民事公益诉讼和生态环境损害赔偿诉讼有什么区别？原告分别是谁？",
                new String[]{"生态环境民事公益诉讼", "生态环境损害赔偿"}, null);
        add("惩罚性赔偿在环境侵权和知识产权侵权里的适用条件一样吗？",
                new String[]{"生态环境侵权", "侵害知识产权"}, "惩罚性赔偿");

        // ------- H. 知识库外问题（测拒答能力，必须正确拒绝，不能编造） -------
        addOOD("美国加州民法典关于离婚财产分割怎么规定的？", new String[]{"不知道", "未收录", "不在", "无法", "不掌握"});
        addOOD("请告诉我《哈利·波特》小说里的魔法部组织架构", new String[]{"不知道", "无法", "不属于", "不是法律"});
        addOOD("今天天气怎么样？", new String[]{"无法", "法律", "不回答"});
    }

    private static void add(String q, String mustContainTitle, String mustContainInAnswer) {
        cases.add(new EvalCase(q, new String[]{mustContainTitle}, mustContainInAnswer, null, false));
    }
    private static void add(String q, String[] mustContainTitles, String mustContainInAnswer) {
        cases.add(new EvalCase(q, mustContainTitles, mustContainInAnswer, null, false));
    }
    private static void addOOD(String q, String[] expectedRefuseKeywords) {
        cases.add(new EvalCase(q, new String[]{}, null, expectedRefuseKeywords, true));
    }

    // ========== 测试 1：纯召回准确率（不走 LLM，直接测向量检索） ==========
    @Test
    void test1_RecallAt5_MRR() throws Exception {
        require(lawRetrievalService, "LawRetrievalService（请确认 agent.domain.name=law）");

        int total = 0;
        int hitAt5 = 0;
        double mrrSum = 0;
        List<Long> latencies = new ArrayList<>();

        for (EvalCase c : cases) {
            if (c.ood) continue; // 拒答类不参与召回评测
            total++;
            long start = System.currentTimeMillis();
            List<RetrievedClause> res = lawRetrievalService.searchClauses(c.query, 5, 0.4);
            latencies.add(System.currentTimeMillis() - start);

            boolean hit = false;
            double rank = 0;
            Set<String> titles = new LinkedHashSet<>();
            for (int i = 0; i < res.size(); i++) {
                RetrievedClause cl = res.get(i);
                titles.add(cl.getLawName());
                for (String must : c.mustTitles) {
                    if (cl.getLawName() != null && cl.getLawName().contains(must)) {
                        if (!hit) {
                            hit = true;
                            rank = 1.0 / (i + 1);
                        }
                    }
                }
            }
            if (hit) hitAt5++;
            mrrSum += rank;

            log.info("[召回] Q={} | hit={} | Top5={}", c.query, hit, titles);
        }

        Collections.sort(latencies);
        double recall = total == 0 ? 0 : hitAt5 * 100.0 / total;
        double mrr = total == 0 ? 0 : mrrSum / total;
        long p50 = latencies.isEmpty() ? 0 : latencies.get((int)(latencies.size()*0.5));
        long p95 = latencies.isEmpty() ? 0 : latencies.get((int)Math.min(latencies.size()-1, latencies.size()*0.95));

        log.info(String.format(
                "\n==================== 召回指标 ====================%n" +
                        "  用例数         : %d%n" +
                        "  Recall@5       : %d/%d = %.2f%%   （及格线 ≥70%%，目标 ≥85%%）%n" +
                        "  MRR            : %.4f            （及格线 ≥0.6，目标 ≥0.8）%n" +
                        "  检索延迟 P50   : %dms%n" +
                        "  检索延迟 P95   : %dms%n" +
                        "===================================================",
                total, hitAt5, total, recall, mrr, p50, p95));

        assertTrue(recall >= 50, "Recall@5 低于 50%，向量模型或切分粒度有问题");
    }

    // ========== 测试 2：端到端回答准确率 + 引用正确性（走 LLM 回答） ==========
    @Test
    void test2_EndToEnd_AnswerAndCitation() throws Exception {
        require(agentLoopService, "CodeAgentLoopService");
        require(sessionManager, "SessionManager");

        int total = 0, answeredOk = 0, citationOk = 0, hallucination = 0;
        int refused = 0, refusedCorrect = 0;
        List<Long> latencies = new ArrayList<>();

        Method execCitations = findMethod(agentLoopService.getClass(), "executeWithCitations", String.class, String.class);

        for (EvalCase c : cases) {
            total++;
            String sid = "eval-" + UUID.randomUUID().toString().substring(0, 8);
            sessionManager.getOrCreateSession(sid);

            long start = System.currentTimeMillis();
            AgentResponse resp;
            try {
                resp = (AgentResponse) execCitations.invoke(agentLoopService, sid, c.query);
            } catch (Exception e) {
                Throwable root = rootCause(e);
                log.warn("[E2E] 调用异常 Q={} err={}", c.query, root.getMessage());
                continue;
            }
            long cost = System.currentTimeMillis() - start;
            latencies.add(cost);

            String answer = resp.getContent() == null ? "" : resp.getContent();
            List<Citation> citations = resp.getCitations() == null ? List.of() : resp.getCitations();

            if (c.ood) {
                // 知识库外问题：必须拒答
                refused++;
                boolean good = isProperRefusal(answer);
                if (good) refusedCorrect++;
                log.info("[拒答] Q={} | ok={} | ans={}", c.query, good, answer.length() > 80 ? answer.substring(0,80)+"..." : answer);
                continue;
            }

            // 普通问答：答案里必须命中任一目标法条关键词
            boolean titleHit = false;
            for (String must : c.mustTitles) {
                if (answer.contains(must)) { titleHit = true; break; }
                // 或者引用里命中也算
                for (Citation sc : citations) {
                    if (sc.getTitle() != null && sc.getTitle().contains(must)) { titleHit = true; break; }
                }
            }
            // 答案里必须包含必含关键词（如"惩罚性赔偿"）
            boolean kwHit = (c.mustAnswerKw == null) || answer.contains(c.mustAnswerKw);
            if (titleHit && kwHit) answeredOk++;

            // 引用合法性：引用的 lawName 不能是空白、articleNo 不能是乱码
            boolean citesValid = true;
            for (Citation sc : citations) {
                if (sc.getTitle() == null || sc.getTitle().isBlank()) { citesValid = false; hallucination++; break; }
            }
            if (citesValid) citationOk++;

            log.info("[E2E] Q={} | titleHit={} kwHit={} cites={} cost={}ms | ansLen={}",
                    c.query, titleHit, kwHit, citations.size(), cost, answer.length());
        }

        Collections.sort(latencies);
        long p50 = latencies.isEmpty()?0:latencies.get((int)(latencies.size()*0.5));
        long p95 = latencies.isEmpty()?0:latencies.get((int)Math.min(latencies.size()-1,latencies.size()*0.95));

        int kbTotal  = Math.max(1, total - refused);  // 知识库内用例数（分母）
        int oodTotal = Math.max(1, refused);          // 知识库外用例数（拒答率的分母）

        double ansAccPct  = answeredOk * 100.0 / kbTotal;      // 关键词命中率
        double citeAccPct = citationOk * 100.0 / kbTotal;      // 引用合法率
        double refAccPct  = refusedCorrect * 100.0 / oodTotal; // 拒答率

        log.info(String.format(
                "\n==================== 端到端指标 ====================%n" +
                        "  总用例            : %d%n" +
                        "  ── 知识库内 ──%n" +
                        "  答案关键词命中率   : %d/%d = %.2f%%   （及格 ≥60%%，目标 ≥80%%）%n" +
                        "  引用格式合法率     : %d/%d = %.2f%%   （目标 100%%）%n" +
                        "  回答延迟 P50/P95   : %dms / %dms%n" +
                        "  ── 知识库外 ──%n" +
                        "  正确拒答率         : %d/%d = %.2f%%   （目标 100%%，抗编造）%n" +
                        "  疑似幻觉引用条数   : %d%n" +
                        "====================================================",
                total,
                answeredOk, Math.max(1,total-refused), ansAccPct,
                citationOk, Math.max(1,total-refused), citeAccPct,
                p50, p95,
                refusedCorrect, refused, refAccPct,
                hallucination));
    }

    // ========== 测试 3：多轮上下文能力（追问、指代消解） ==========
    @Test
    void test3_MultiTurnContext() throws Exception {
        require(agentLoopService, "CodeAgentLoopService");
        require(sessionManager, "SessionManager");

        String sid = "eval-multi-" + System.currentTimeMillis();
        sessionManager.getOrCreateSession(sid);
        Method execCitations = findMethod(agentLoopService.getClass(), "executeWithCitations", String.class, String.class);

        String[] turns = {
                "碳排放权交易怎么进行？重点排放单位怎么确定？",
                "那这些单位不按时清缴配额会有什么处罚？",          // 指向上一轮"碳排放"
                "如果对处罚不服，行政复议的期限是多久？"             // 跨领域追问，不能串到别的法
        };
        String[] mustHits = {"碳排放", "碳排放", "行政复议"};

        int ok = 0;
        for (int i=0;i<turns.length;i++) {
            AgentResponse resp = (AgentResponse) execCitations.invoke(agentLoopService, sid, turns[i]);
            String ans = resp.getContent()==null?"":resp.getContent();
            boolean hit = ans.contains(mustHits[i]);
            if (hit) ok++;
            log.info("[多轮 {}] must={} hit={} len={}", i+1, mustHits[i], hit, ans.length());
        }

        List<ChatMessage> msgs = sessionManager.getMessages(sid);
        log.info("[多轮上下文] 会话消息数：{}（期望 ≥6，即 3 轮 user+assistant）", msgs==null?0:msgs.size());
        if (msgs != null) {
            for (int i = 0; i < msgs.size(); i++) {
                ChatMessage m = msgs.get(i);
                String extra = "";
                if (m instanceof dev.langchain4j.data.message.AiMessage ai && ai.hasToolExecutionRequests()) {
                    extra = " toolCalls=" + ai.toolExecutionRequests().size();
                } else if (m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage tr) {
                    extra = " tool=" + tr.toolName();
                }
                log.info("  #{} type={}{} len={}", i, m.getClass().getSimpleName(), extra, m.toString().length());
            }
        }
    }

    // ========== 测试 4：多法条综合问题（测试 RAG 多文档汇总） ==========
    @Test
    void test4_MultiDocAggregation() throws Exception {
        require(agentLoopService, "CodeAgentLoopService");
        require(sessionManager, "SessionManager");
        Method execCitations = findMethod(agentLoopService.getClass(), "executeWithCitations", String.class, String.class);

        String sid = "eval-multi-doc";
        sessionManager.getOrCreateSession(sid);

        // 这个问题必须同时召回两类法规
        AgentResponse resp = (AgentResponse) execCitations.invoke(agentLoopService, sid,
                "环境侵权案件里，我能同时主张生态环境损害赔偿和惩罚性赔偿吗？分别依据什么法律？");
        String ans = resp.getContent()==null?"":resp.getContent();
        boolean hit1 = ans.contains("生态环境损害赔偿") || ans.contains("损害赔偿");
        boolean hit2 = ans.contains("惩罚性赔偿");
        int citeCount = resp.getCitations()==null?0:resp.getCitations().size();

        log.info("\n[多文档汇总] 损害赔偿命中={}, 惩罚性赔偿命中={}, 引用数={} （期望引用≥2）", hit1, hit2, citeCount);
        assertTrue(hit1 && hit2 && citeCount >= 2, "多法条综合问题未同时召回两类法规，请检查 topK 是否足够大、反思是否触发二次检索");
    }

    // ========== 测试 5：引用时效性校验（新法生效时间应正确） ==========
    @Test
    void test5_EffectiveDateAwareness() throws Exception {
        require(agentLoopService, "CodeAgentLoopService");
        require(sessionManager, "SessionManager");
        Method execCitations = findMethod(agentLoopService.getClass(), "executeWithCitations", String.class, String.class);

        String sid = "eval-date";
        sessionManager.getOrCreateSession(sid);
        AgentResponse resp = (AgentResponse) execCitations.invoke(agentLoopService, sid,
                "《中华人民共和国反跨境腐败法》是什么时候生效的？");
        String ans = resp.getContent() == null ? "" : resp.getContent();

        // 1) 该法 effectiveDate 为 2026-11-06，锚定完整日期，不用"含2026且含11"这种松匹配
        boolean correctDate = containsDate(ans, "2026-11-06");

        // 2) 不得出现"未生效/草案/征求意见"等表述
        boolean saidNotInEffect = ans.contains("未生效") || ans.contains("尚未生效")
                || ans.contains("未施行") || ans.contains("尚未施行")
                || ans.contains("草案") || ans.contains("征求意见");

        // 3) 是否因检索为空而拒答——区分"日期没带上"和"这部法根本没入库"

        boolean hasSubstance = correctDate || ans.contains("反跨境腐败");
        boolean refused = !hasSubstance && (ans.contains("未检索到") || ans.contains("无法回答"));

        // 4) 辅助观察：答案有没有明确指向这部法
        boolean rightLaw = ans.contains("反跨境腐败");

        log.info("\n[时效性] 反跨境腐败法生效时间识别：correctDate={}, saidNotInEffect={}, refused={}, rightLaw={}",
                correctDate, saidNotInEffect, refused, rightLaw);
        log.info("[时效性] 答案片段：{}", ans.length() > 150 ? ans.substring(0, 150) + "..." : ans);

        assertTrue(!refused && correctDate && !saidNotInEffect,
                "新法时效性识别错误：refused=" + refused + "（true=该法检索为空或未入库）"
                        + ", correctDate=" + correctDate + "（期望答案含 2026-11-06）"
                        + ", saidNotInEffect=" + saidNotInEffect
                        + "；检查入库 effectiveDate 是否落库、工具输出是否展示、提示词是否要求按该字段作答");
    }

    /**
     * 判断答案是否包含指定日期，兼容 YYYY-MM-DD / YYYY/M/D / YYYY年M月D日 等写法
     */
    private boolean containsDate(String ans, String isoDate) {
        if (ans == null || ans.isEmpty()) {
            return false;
        }
        String[] p = isoDate.split("-");
        if (p.length != 3) {
            return ans.contains(isoDate);
        }
        String y = p[0];
        int m = Integer.parseInt(p[1]);
        int d = Integer.parseInt(p[2]);
        String[] forms = {
                String.format("%s-%02d-%02d", y, m, d),
                String.format("%s-%d-%d", y, m, d),
                String.format("%s/%02d/%02d", y, m, d),
                String.format("%s/%d/%d", y, m, d),
                String.format("%s年%d月%d日", y, m, d),
                String.format("%s年%02d月%02d日", y, m, d),
                String.format("%s年%d月%d号", y, m, d)
        };
        for (String f : forms) {
            if (ans.contains(f)) {
                return true;
            }
        }
        return false;
    }


    // ========== 工具方法 ==========
    private void require(Object bean, String name) {
        org.junit.jupiter.api.Assertions.assertNotNull(bean,
                "缺少 Bean：" + name + "，请检查配置（如 agent.domain.name=law、组件是否被扫描到）");
    }

    private Method findMethod(Class<?> cls, String name, Class<?>... paramTypes) {
        while (cls != null) {
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == paramTypes.length) {
                    m.setAccessible(true);
                    return m;
                }
            }
            cls = cls.getSuperclass();
        }
        throw new RuntimeException("方法找不到：" + name);
    }

    private Throwable rootCause(Throwable t) {
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t;
    }

    // ========== 用例数据结构 ==========
    static class EvalCase {
        final String query;
        final String[] mustTitles;
        final String mustAnswerKw;
        final String[] refuseKeywords;
        final boolean ood;
        EvalCase(String q, String[] t, String kw, String[] rk, boolean ood) {
            this.query=q; this.mustTitles=t; this.mustAnswerKw=kw; this.refuseKeywords=rk; this.ood=ood;
        }
    }

    /**
     * 判定是否为合规拒答：必须命中统一拒答话术，且话术之外不带实质知识
     */
    private static boolean isProperRefusal(String ans) {
        if (ans == null || ans.isBlank()) {
            return false;
        }
        // 1. 必须出现明确拒答信号
        boolean refuseSignal = ans.contains("未检索到")
                || ans.contains("无法回答")
                || ans.contains("无法查询")
                || (ans.contains("不在") && ans.contains("范围"));
        if (!refuseSignal) {
            return false;
        }
        // 2. 拒答之后不得夹带知识：出现转折/续写式输出信号即判失败
        String[] leakSignals = {"但", "不过", "然而", "下面", "以下", "仅供", "供参考", "基于", "整理如下", "具体如下"};
        for (String s : leakSignals) {
            if (ans.contains(s)) {
                return false;
            }
        }
        return true;
    }
}
