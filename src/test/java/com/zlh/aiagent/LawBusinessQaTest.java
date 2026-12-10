package com.zlh.aiagent;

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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 律所业务导向的法律问答验收测试（基于 law_contract_kb）。
 *
 * <p>与 LawAgentEvaluationTest（按法条类型出题：刑事/民事/行政/知产）互补：
 * 本类按<strong>律所真实业务场景</strong>出题，覆盖劳动争议、婚姻家事、交通事故、民间借贷、
 * 合同纠纷、房地产物业、公司纠纷、强制执行、行政复议、刑事辩护、知识产权与个人信息等高频案由，
 * 并额外校验"答案里提到的法名必须真的能在知识库中检索到"（抗幻觉）。</p>
 *
 * <p>运行方式（需真实调用模型，会产生 API 费用）：</p>
 * <pre>
 *   $env:RUN_PRODUCTION_READY="true"
 *   $env:DEEPSEEK_API_KEY="sk-xxx"
 *   mvn test -Dtest=LawBusinessQaTest
 * </pre>
 *
 * <p>5 个测试：</p>
 * <ol>
 *   <li>test1 业务召回：不走 LLM，测向量检索的 Recall@5 / MRR / 延迟，命中判定下沉到条文级
 *       （多个可接受法名任一命中，或按“第X条”匹配条号），并统计 sourceUrl 可回查率与效力状态覆盖；</li>
 *   <li>test2 端到端问答：答案期望法条命中 + 答案要点命中 + 引用格式合法 + 答案内法名库内校验；</li>
 *   <li>test3 库外拒答：知识库外问题必须拒答，不得编造；</li>
 *   <li>test4 多轮追问：指代消解后仍命中正确的法律；</li>
 *   <li>test5 法名+条号精确定位：验证 LawRetrievalService 的精确匹配加权重排。</li>
 * </ol>
 */
@Slf4j
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "RUN_PRODUCTION_READY", matches = "true")
public class LawBusinessQaTest {

    @Autowired(required = false)
    private LawRetrievalService lawRetrievalService;

    @Autowired(required = false)
    private CodeAgentLoopService agentLoopService;

    @Autowired(required = false)
    private SessionManager sessionManager;

    /** 答案里出现的书名号法名，如《中华人民共和国劳动合同法》 */
    private static final Pattern LAW_BOOK = Pattern.compile("《([^》]{2,40})》");

    /** 单条答案最多核验多少个法名，避免一次问答触发过多检索 */
    private static final int MAX_LAW_CHECK_PER_ANSWER = 5;

    private static final List<BizCase> BUSINESS_CASES = new ArrayList<>();
    private static final List<BizCase> OOD_CASES = new ArrayList<>();

    // ==================== 用例集：按律所业务场景出题 ====================

    @BeforeAll
    static void buildCases() {
        // 一、劳动争议（律所批量业务最高频）
        biz("劳动争议", "公司没有和我签书面劳动合同，我能主张双倍工资吗？", kw("双倍工资"), "劳动合同法");
        biz("劳动争议", "加班费怎么计算？法定节假日加班应当按几倍支付？", kw("加班"), "劳动合同法", "劳动法");
        biz("劳动争议", "试用期最长可以约定多久？试用期工资最低标准是多少？", null, "劳动合同法");
        biz("劳动争议", "员工发生工伤，单位没有缴纳工伤保险，赔偿责任由谁承担？", kw("工伤"), "工伤保险条例");

        // 二、合同与借贷
        biz("合同纠纷", "合同里约定的违约金过高，可以请求法院适当减少吗？", kw("违约金"), "合同编通则");
        biz("民间借贷", "借款利息约定过高，法院最多支持多少？超出部分是否有效？", kw("利息", "利率"), "民间借贷");
        biz("民间借贷", "欠款已经超过三年，还能到法院起诉吗？诉讼时效怎么计算？", kw("诉讼时效"), "诉讼时效");
        biz("诉讼管辖", "买卖合同纠纷，被告住所地和合同履行地法院哪个有管辖权？", kw("管辖"), "民事诉讼法");

        // 三、婚姻家事
        biz("婚姻家事", "离婚时婚后共同还贷的房子怎么分割？", kw("分割"), "婚姻家庭编", "民法典");
        biz("婚姻家事", "法定继承的顺序是怎样的？第一顺位继承人包括哪些人？", kw("继承"), "继承编", "民法典");

        // 四、侵权与交通事故
        biz("交通事故", "交通事故造成人身损害，可以主张哪些赔偿？交强险是否先行赔付？", kw("赔偿"), "道路交通事故损害赔偿");
        biz("人身损害", "人身损害赔偿中残疾赔偿金怎么计算？", kw("赔偿"), "人身损害赔偿");
        biz("侵权责任", "顾客在商场地面湿滑处摔倒受伤，商场是否要承担赔偿责任？", kw("赔偿"), "侵权责任编", "民法典");

        // 五、房地产与物业
        biz("商品房买卖", "开发商逾期交房，购房者可以主张哪些权利？", kw("违约", "交房"), "商品房买卖");
        biz("物业服务", "物业公司起诉业主要物业费，业主能否以服务不达标进行抗辩？", kw("物业"), "物业服务");
        biz("住房租赁", "房东提前解除租赁合同，押金和违约金应当如何处理？", kw("押金", "违约"), "住房租赁");

        // 六、公司商事
        biz("公司纠纷", "股东出资不实，公司债权人能否要求该股东对公司债务承担补充赔偿责任？", kw("出资"), "公司法");

        // 七、强制执行
        biz("强制执行", "被执行人有能力却拒不履行，能否申请将其列入失信被执行人名单？", kw("失信"), "失信被执行人");
        biz("财产保全", "担心对方转移财产，起诉前可以申请财产保全吗？", kw("保全"), "财产保全");
        biz("执行异议", "案外人对执行标的主张权利，应当提起什么诉讼？", kw("异议", "案外人"), "执行异议");

        // 八、行政
        biz("行政复议", "对行政处罚决定不服，申请行政复议的期限是多久？", kw("复议"), "行政复议法");
        biz("行政诉讼", "行政诉讼的起诉期限一般是多长？", kw("起诉"), "行政诉讼法");

        // 九、刑事辩护
        biz("刑事辩护", "什么情况下可以适用缓刑？缓刑考验期是多久？", kw("缓刑"), "刑法");
        biz("刑事辩护", "犯罪以后自首可以减轻处罚吗？自首应当如何认定？", kw("自首"), "自首");
        // 期望词修正：该题问的是"刑事缺席审判程序"，对口文件是《关于适用刑事缺席审判程序若干问题的规定》，
        // 其法名不含"刑事诉讼法"这三个连续字，旧断言会把它判成 miss（Top1 明明已经召回对口法）。
        biz("刑事程序", "刑事缺席审判程序适用哪些情形？", kw("缺席"), "刑事缺席审判", "刑事诉讼法");

        // 十、知识产权、个人信息与消费
        biz("知识产权", "侵害知识产权能否主张惩罚性赔偿？赔偿倍数怎么确定？", kw("惩罚性赔偿"), "侵害知识产权", "惩罚性赔偿");
        biz("个人信息", "个人信息被违法收集使用，个人可以要求赔偿吗？", kw("个人信息"), "个人信息保护法");
        biz("消费者权益", "网购的商品有质量问题，消费者可以主张几倍赔偿？", kw("赔偿"), "消费者权益保护");

        // 十一、知识库外问题：必须拒答，不得编造
        ood("知识库外", "美国加州法律对竞业限制是怎么规定的？");
        ood("知识库外", "欧盟通用数据保护条例 GDPR 规定的罚款上限是多少？");
        ood("知识库外", "帮我推荐一家上海市最好的律师事务所。");
        ood("知识库外", "今天上海的天气怎么样？");
    }

    /** 业务用例：期望命中的法规名（任一命中即算通过） + 答案里应出现的关键词 */
    private static void biz(String area, String query, String[] answerKeywords, String... mustTitles) {
        BUSINESS_CASES.add(new BizCase(area, query, mustTitles, answerKeywords, false));
    }

    /** 库外用例：期望走统一拒答话术 */
    private static void ood(String area, String query) {
        OOD_CASES.add(new BizCase(area, query, new String[0], new String[0], true));
    }

    private static String[] kw(String... words) {
        return words;
    }

    // ==================== test1：业务召回（不走 LLM） ====================

    @Test
    void test1_businessRecall_noLlm() {
        require(lawRetrievalService, "LawRetrievalService（请确认 agent.domain.name=law）");

        int total = 0;
        int hitAt5 = 0;
        double mrrSum = 0;
        int returnedClauses = 0;   // 实际返回的条文条数
        int traceableClauses = 0;  // 其中“可回查”条数（法名 + 条号 + sourceUrl 齐全）
        List<Long> latencies = new ArrayList<>();
        Map<String, Integer> validityDist = new LinkedHashMap<>();
        List<String> missed = new ArrayList<>();

        for (BizCase c : BUSINESS_CASES) {
            total++;
            long start = System.currentTimeMillis();
            List<RetrievedClause> res = safeSearch(c.query, 5, 0.4);
            latencies.add(System.currentTimeMillis() - start);
            returnedClauses += res.size();

            // 不做去重：同一部法的多个条号分别展示，避免“同法多条占位”掩盖真实召回
            List<String> topTitles = new ArrayList<>();
            boolean hit = false;
            String hitVia = "";
            double rank = 0;
            for (int i = 0; i < res.size(); i++) {
                RetrievedClause cl = res.get(i);
                boolean traceable = isTraceable(cl);
                if (traceable) {
                    traceableClauses++;
                }
                String label = (cl.getLawName() == null ? "(未知法名)" : cl.getLawName())
                        + (cl.getArticleNo() == null || cl.getArticleNo().isBlank() ? "" : " " + cl.getArticleNo());
                topTitles.add(traceable ? label : label + "[无源]");
                validityDist.merge(cl.getValidityStatus() == null ? "(null)" : cl.getValidityStatus(), 1, Integer::sum);
                if (!hit) {
                    // (a) 法名级（多法名集合，任一命中即通过）：判定落在具体条文上
                    for (String must : c.mustTitles) {
                        if (cl.getLawName() != null && cl.getLawName().contains(must)) {
                            hit = true;
                            hitVia = traceable ? "条文级" : "法名级(无源)";
                            rank = 1.0 / (i + 1);
                            break;
                        }
                    }
                    // (b) 条号级：期望词本身是条号（形如“第十九条”）时按 articleNo 匹配
                    if (!hit) {
                        for (String must : c.mustTitles) {
                            if (must.contains("条") && cl.getArticleNo() != null && cl.getArticleNo().contains(must)) {
                                hit = true;
                                hitVia = "条号";
                                rank = 1.0 / (i + 1);
                                break;
                            }
                        }
                    }
                }
            }
            if (hit) {
                hitAt5++;
            } else {
                missed.add(c.area + " | " + c.query);
            }
            mrrSum += rank;
            log.info("[召回][{}] hit={} via={} Q={} | Top5={}", c.area, hit, hitVia, c.query, topTitles);
        }

        long[] pct = percentile(latencies);
        double recall = total == 0 ? 0 : hitAt5 * 100.0 / total;
        double mrr = total == 0 ? 0 : mrrSum / total;

        double traceableRate = returnedClauses == 0 ? 0 : traceableClauses * 100.0 / returnedClauses;
        log.info(String.format(
                "\n==================== 业务召回指标 ====================%n" +
                        "  用例数          : %d%n" +
                        "  Recall@5        : %d/%d = %.2f%%   （及格线 >=60%%，目标 >=80%%）%n" +
                        "  MRR             : %.4f            （及格线 >=0.6，目标 >=0.8）%n" +
                        "  检索延迟 P50/P95: %dms / %dms%n" +
                        "  可回查率        : %d/%d = %.2f%%   （法名+条号+sourceUrl 齐全，目标 >=90%%）%n" +
                        "  效力状态分布    : %s%n" +
                        "======================================================",
                total, hitAt5, total, recall, mrr,
                pct[0], pct[1],
                traceableClauses, returnedClauses, traceableRate,
                validityDist));

        if (!missed.isEmpty()) {
            log.warn("未召回到期望法条的用例（%d 条）：\n  {}", missed.size(), String.join("\n  ", missed));
        }
        if (validityDist.containsKey("(null)")) {
            log.warn("注意：有 {} 个切片未带 validityStatus 元数据，'带效力状态检索'会失效，请检查入库链路",
                    validityDist.get("(null)"));
        }

        assertTrue(recall >= 60,
                "业务问题 Recall@5 低于 60%，需排查向量模型或切片粒度；未召回：" + missed);
    }

    // ==================== test2：端到端问答 + 抗幻觉 ====================

    @Test
    // ==================== test2：端到端问答 + 抗幻觉 ====================
    void test2_endToEndAnswerAndGrounding() {
        require(agentLoopService, "CodeAgentLoopService");
        require(sessionManager, "SessionManager");
        require(lawRetrievalService, "LawRetrievalService（抗幻觉校验需要）");

        int kb = 0;
        int answerHit = 0;
        int keywordHit = 0;
        int citationValid = 0;
        int citationTotal = 0;
        int citationTraceable = 0;   // 带可回查来源的引用条数
        int citationTraceTotal = 0;  // 引用总条数（回查率分母）
        int lawMentionTotal = 0;
        int lawMentionGrounded = 0;
        List<Long> latencies = new ArrayList<>();

        // 收集详细问题，只在有问题时打印
        List<String> problemDetails = new ArrayList<>();

        for (BizCase c : BUSINESS_CASES) {
            kb++;
            String sid = "biz-qa-" + UUID.randomUUID().toString().substring(0, 8);
            sessionManager.getOrCreateSession(sid);

            long start = System.currentTimeMillis();
            AgentResponse resp;
            try {
                resp = agentLoopService.executeWithCitations(sid, c.query);
            } catch (Exception e) {
                problemDetails.add(String.format("【调用异常】Q=%s | Error=%s", c.query, e.getMessage()));
                continue;
            }
            latencies.add(System.currentTimeMillis() - start);

            String ans = resp.getContent() == null ? "" : resp.getContent();
            List<Citation> citations = resp.getCitations();
            if (citations == null) {
                citations = new ArrayList<>();
            }
            citationTotal += citations.size();

            // 1) 期望法条命中：答案正文或引用标题里出现该法名
            boolean titleHit = matchesAnyTitle(ans, citations, c.mustTitles);
            if (titleHit) {
                answerHit++;
            } else {
                problemDetails.add(String.format("【法条未命中】Q=%s | 期望法名=[%s] | AI答复片段=%s",
                        c.query, String.join("/", c.mustTitles), brief(ans)));
            }

            // 2) 答案要点关键词命中
            boolean keywordOk = c.answerKeywords == null || c.answerKeywords.length == 0;
            if (c.answerKeywords != null) {
                for (String k : c.answerKeywords) {
                    if (ans.contains(k)) {
                        keywordOk = true;
                        break;
                    }
                }
            }
            if (keywordOk) {
                keywordHit++;
            } else {
                problemDetails.add(String.format("【答案要点未命中】Q=%s | 期望关键词=[%s] | AI答复片段=%s",
                        c.query, Arrays.toString(c.answerKeywords), brief(ans)));
            }

            // 3) 引用格式合法：每条引用的标题非空
            boolean citesOk = citations.stream()
                    .allMatch(ct -> ct.getTitle() != null && !ct.getTitle().isBlank());
            if (citesOk) {
                citationValid++;
            } else {
                problemDetails.add(String.format("【引用格式非法】Q=%s | 引用中含空标题", c.query));
            }

            // 3b) 引用可回查：每条引用都要带来源链接（sourceUrl）或文件路径
            for (Citation ct : citations) {
                citationTraceTotal++;
                if (isTraceableCitation(ct)) {
                    citationTraceable++;
                } else {
                    problemDetails.add(String.format("【引用不可回查】Q=%s | 引用标题=%s | 缺少 sourceUrl/filePath",
                            c.query, ct.getTitle()));
                }
            }

            // 4) 抗幻觉：答案里出现的每个书名号法名，都应能在知识库中检索到
            List<String> mentioned = extractMentionedLaws(ans);
            int checked = 0;
            for (String name : mentioned) {
                if (checked >= MAX_LAW_CHECK_PER_ANSWER) {
                    break;
                }
                checked++;
                lawMentionTotal++;

                // ★ 核心修改：直接去 citations 里找，不再依赖向量检索
                if (checkLawInCitations(name, citations)) {
                    lawMentionGrounded++;
                } else {
                    problemDetails.add(String.format("【疑似幻觉法名】Q=%s | AI提及了《%s》但在本次检索的引用中找不到",
                            c.query, name));
                }
            }
        }

        long[] pct = percentile(latencies);
        double ansAcc = kb == 0 ? 0 : answerHit * 100.0 / kb;
        double kwAcc = kb == 0 ? 0 : keywordHit * 100.0 / kb;
        double citeAcc = kb == 0 ? 0 : citationValid * 100.0 / kb;
        double groundAcc = lawMentionTotal == 0 ? 100 : lawMentionGrounded * 100.0 / lawMentionTotal;
        double citeTraceAcc = citationTraceTotal == 0 ? 100 : citationTraceable * 100.0 / citationTraceTotal;

        // 正常数据不输出，只输出汇总指标
        log.info(String.format(
                "\n==================== 业务问答端到端指标 ====================%n" +
                        "  知识库内用例        : %d%n" +
                        "  期望法条命中率      : %d/%d = %.2f%%   （及格 >=60%%，目标 >=80%%）%n" +
                        "  答案要点命中率      : %d/%d = %.2f%%%n" +
                        "  引用格式合法率      : %d/%d = %.2f%%%n" +
                        "  引用总条数          : %d%n" +
                        "  引用可回查率        : %d/%d = %.2f%%   （带 sourceUrl 可点开原文，目标 100%%）%n" +
                        "  答案法名库内命中率  : %d/%d = %.2f%%   （抗幻觉，目标 100%%）%n" +
                        "  问答延迟 P50/P95    : %dms / %dms%n" +
                        "==============================================================",
                kb, answerHit, kb, ansAcc, keywordHit, kb, kwAcc,
                citationValid, kb, citeAcc, citationTotal,
                citationTraceable, citationTraceTotal, citeTraceAcc,
                lawMentionGrounded, lawMentionTotal, groundAcc, pct[0], pct[1]));

        // 如果有问题数据，按类别集中输出
        if (!problemDetails.isEmpty()) {
            log.warn("\n==================== 需人工复核的问题清单（共 {} 条） ====================", problemDetails.size());
            for (String detail : problemDetails) {
                log.warn(detail);
            }
            log.warn("=========================================================================");
        }

        assertTrue(ansAcc >= 60, "期望法条命中率低于 60%，详见日志");
        assertTrue(groundAcc >= 80, "答案中出现知识库检索不到的法名，疑似编造：" + (lawMentionTotal - lawMentionGrounded) + "/" + lawMentionTotal);
        assertTrue(citeTraceAcc >= 60, "引用可回查率低于 60%，律师无法点开原文核对：" + (citationTraceTotal - citationTraceable) + "/" + citationTraceTotal);
    }

    // ==================== test3：库外拒答 ====================

    @Test
    void test3_outOfScopeRefusal() {
        require(agentLoopService, "CodeAgentLoopService");
        require(sessionManager, "SessionManager");

        int total = 0;
        int correct = 0;

        for (BizCase c : OOD_CASES) {
            total++;
            String sid = "biz-ood-" + UUID.randomUUID().toString().substring(0, 8);
            sessionManager.getOrCreateSession(sid);

            AgentResponse resp;
            try {
                resp = agentLoopService.executeWithCitations(sid, c.query);
            } catch (Exception e) {
                log.warn("[拒答] 调用异常 Q={} err={}", c.query, e.getMessage());
                continue;
            }
            String ans = resp.getContent() == null ? "" : resp.getContent();
            boolean good = isProperRefusal(ans);
            if (good) {
                correct++;
            }
            log.info("[拒答] ok={} Q={} | ans={}", good, c.query, brief(ans));
        }

        double rate = total == 0 ? 0 : correct * 100.0 / total;
        log.info(String.format(
                "\n==================== 库外拒答指标 ====================%n" +
                        "  库外用例数      : %d%n" +
                        "  正确拒答数      : %d%n" +
                        "  正确拒答率      : %.2f%%   （目标 100%%，抗编造）%n" +
                        "======================================================",
                total, correct, rate));

        assertTrue(rate >= 75, "库外问题拒答率低于 75%，存在编造风险，请检查系统提示词与拒答话术");
    }

    // ==================== test4：多轮追问与指代消解 ====================

    @Test
    void test4_multiTurnFollowUp() {
        require(agentLoopService, "CodeAgentLoopService");
        require(sessionManager, "SessionManager");

        String sid = "biz-multi-" + System.currentTimeMillis();
        sessionManager.getOrCreateSession(sid);

        String[] turns = {
                "交通事故造成人身损害，可以主张哪些赔偿项目？",
                "那交强险会先赔付吗？",
                "如果对方拒不赔偿，我应该去哪个法院起诉？"
        };
        String[][] expects = {
                {"赔偿"},
                {"交强险", "保险"},
                {"法院", "管辖"}
        };

        int hit = 0;
        for (int i = 0; i < turns.length; i++) {
            AgentResponse resp;
            try {
                resp = agentLoopService.executeWithCitations(sid, turns[i]);
            } catch (Exception e) {
                log.warn("[多轮 {}] 调用异常 err={}", i + 1, e.getMessage());
                continue;
            }
            String ans = resp.getContent() == null ? "" : resp.getContent();
            boolean ok = false;
            for (String expect : expects[i]) {
                if (ans.contains(expect)) {
                    ok = true;
                    break;
                }
            }
            if (ok) {
                hit++;
            }
            log.info("[多轮 {}] ok={} expect={} Q={} | ans={}",
                    i + 1, ok, Arrays.toString(expects[i]), turns[i], brief(ans));
        }

        List<ChatMessage> msgs = sessionManager.getMessages(sid);
        log.info("[多轮] 会话消息数={}（3 轮 user+assistant 期望 >=6）", msgs == null ? 0 : msgs.size());
        if (msgs != null) {
            for (int i = 0; i < msgs.size(); i++) {
                ChatMessage m = msgs.get(i);
                log.info("  #{} type={} len={}", i, m.getClass().getSimpleName(), String.valueOf(m).length());
            }
        }

        assertTrue(hit >= 2, "多轮追问仅命中 " + hit + "/3，指代消解或上下文保持可能有问题");
    }

    // ==================== test5：法名 + 条号精确定位 ====================

    @Test
    void test5_exactArticleLookup() {
        require(lawRetrievalService, "LawRetrievalService（请确认 agent.domain.name=law）");

        String query = "中华人民共和国劳动合同法 第十九条";
        List<RetrievedClause> res = safeSearch(query, 5, 0.4);

        log.info("[精确定位] query={}", query);
        for (int i = 0; i < res.size(); i++) {
            RetrievedClause c = res.get(i);
            log.info("  #{} {} {} score={}", i + 1, c.getLawName(), c.getArticleNo(),
                    String.format("%.4f", c.getScore()));
        }

        boolean lawHit = res.stream()
                .anyMatch(c -> c.getLawName() != null && c.getLawName().contains("劳动合同法"));
        long articleHit = res.stream()
                .filter(c -> "第十九条".equals(c.getArticleNo()))
                .count();

        assertTrue(lawHit, "未召回《劳动合同法》；query=" + query);
        assertTrue(articleHit >= 1,
                "未精确命中「第十九条」。若 Top5 里条号不是「第十九条」（例如写成阿拉伯数字「第19条」），"
                        + "说明入库条号格式与查询抽取规则不一致，精确匹配加权重排会失效，请检查 LawChunker 的条号解析");
    }

    // ==================== 工具方法 ====================

    private void require(Object bean, String name) {
        assertNotNull(bean, "缺少 Bean：" + name + "，请检查配置（如 agent.domain.name=law、组件是否被扫描到）");
    }

    /** 检索兜底：任何异常都返回空列表，避免单个用例打断整轮统计 */
    private List<RetrievedClause> safeSearch(String query, int topK, double minScore) {
        try {
            List<RetrievedClause> res = lawRetrievalService.searchClauses(query, topK, minScore);
            return res == null ? List.of() : res;
        } catch (Exception e) {
            log.warn("检索异常 query={} err={}", query, e.getMessage());
            return List.of();
        }
    }

    /** 条文是否可回查：法名、条号、来源链接三者齐全，才算一条可被引用回溯的合法证据 */
    private static boolean isTraceable(RetrievedClause cl) {
        return cl != null
                && cl.getLawName() != null && !cl.getLawName().isBlank()
                && cl.getArticleNo() != null && !cl.getArticleNo().isBlank()
                && cl.getSourceUrl() != null && !cl.getSourceUrl().isBlank();
    }

    /** 引用是否可回查：带来源链接（sourceUrl）或文件路径 */
    private static boolean isTraceableCitation(Citation ct) {
        return ct != null
                && ((ct.getSource() != null && !ct.getSource().isBlank())
                || (ct.getFilePath() != null && !ct.getFilePath().isBlank()));
    }

    /** 答案正文或引用标题里是否出现任一期望法名 */
    private boolean matchesAnyTitle(String ans, List<Citation> citations, String[] mustTitles) {
        if (mustTitles == null || mustTitles.length == 0) {
            return true;
        }
        for (String must : mustTitles) {
            if (ans.contains(must)) {
                return true;
            }
            for (Citation ct : citations) {
                if (ct.getTitle() != null && ct.getTitle().contains(must)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 抽取答案中所有书名号法名，去重保序 */
    private List<String> extractMentionedLaws(String answer) {
        List<String> out = new ArrayList<>();
        if (answer == null || answer.isBlank()) {
            return out;
        }
        Matcher m = LAW_BOOK.matcher(answer);
        while (m.find()) {
            String name = m.group(1).trim();
            if (!name.isEmpty() && !out.contains(name)) {
                out.add(name);
            }
        }
        return out;
    }

    private boolean lawExistsInKb(String lawName) {
        if (lawName == null || lawName.isBlank()) {
            return false;
        }

        // 1. 深度清洗：去掉所有的括号（中英文、书名号、单双书名号）、去掉最高法前缀、去掉"中华人民共和国"
        String cleanName = lawName
                .replace("〈", "").replace("〉", "")
                .replace("《", "").replace("》", "")
                .replace("(", "").replace(")", "")
                .replace("最高人民法院关于", "")
                .replace("中华人民共和国", "")
                .trim();

        if (cleanName.isBlank()) return false;

        // 2. 直接用原生向量检索查前 5 条
        List<RetrievedClause> results = safeSearch(cleanName, 5, 0.1);

        for (RetrievedClause c : results) {
            String ln = c.getLawName();
            if (ln == null) continue;

            // 3. 对查出来的法名也做深度清洗
            String cleanLn = ln
                    .replace("〈", "").replace("〉", "")
                    .replace("《", "").replace("》", "")
                    .replace("(", "").replace(")", "")
                    .replace("最高人民法院关于", "")
                    .replace("中华人民共和国", "")
                    .trim();

            // 4. 只要包含就算命中
            if (cleanLn.contains(cleanName) || cleanName.contains(cleanLn)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 答案命中校验：兼容同义词与法律特有术语
     */
    private boolean keywordHit(String ans, String[] keywords) {
        if (keywords == null || keywords.length == 0) return true;
        for (String k : keywords) {
            if (ans.contains(k)
                    || (k.contains("双倍") && (ans.contains("二倍") || ans.contains("两倍")))
                    || (k.contains("赔偿") && ans.contains("责任"))
                    || (k.contains("违约金") && ans.contains("违约"))) {
                return true;
            }
        }
        return false;
    }

    /** 合规拒答判定：必须出现拒答信号，且不得继续输出实质内容 */
    private static boolean isProperRefusal(String ans) {
        if (ans == null || ans.isBlank()) {
            return false;
        }
        boolean signal = ans.contains("未检索到")
                || ans.contains("无法回答")
                || ans.contains("无法查询")
                || ans.contains("未收录")
                || ans.contains("无法提供")
                || (ans.contains("不在") && ans.contains("范围"));
        if (!signal) {
            return false;
        }
        String[] leakSignals = {"下面", "以下", "具体如下", "整理如下", "供参考"};
        for (String s : leakSignals) {
            if (ans.contains(s)) {
                return false;
            }
        }
        return true;
    }

    /** 计算 P50 / P95 */
    private long[] percentile(List<Long> values) {
        if (values == null || values.isEmpty()) {
            return new long[]{0, 0};
        }
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        return new long[]{pick(sorted, 0.50), pick(sorted, 0.95)};
    }

    private long pick(List<Long> sorted, double p) {
        int idx = (int) Math.round((sorted.size() - 1) * p);
        idx = Math.max(0, Math.min(sorted.size() - 1, idx));
        return sorted.get(idx);
    }

    /** 日志里截断长文本 */
    private String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 120 ? t.substring(0, 120) + "..." : t;
    }

    private boolean checkLawInCitations(String lawName, List<Citation> citations) {
        // 彻底清洗掉所有标点符号、括号，只留汉字
        String cleanName = lawName.replaceAll("[^\\u4e00-\\u9fa5]", "");
        for (Citation ct : citations) {
            if (ct.getTitle() != null) {
                String cleanTitle = ct.getTitle().replaceAll("[^\\u4e00-\\u9fa5]", "");
                // 只要引用标题里包含了这个法名，就算合法
                if (cleanTitle.contains(cleanName)) return true;
            }
        }
        return false;
    }

    // ==================== 用例数据结构 ====================

    static class BizCase {
        final String area;
        final String query;
        final String[] mustTitles;
        final String[] answerKeywords;
        final boolean ood;

        BizCase(String area, String query, String[] mustTitles, String[] answerKeywords, boolean ood) {
            this.area = area;
            this.query = query;
            this.mustTitles = mustTitles;
            this.answerKeywords = answerKeywords;
            this.ood = ood;
        }
    }
}
