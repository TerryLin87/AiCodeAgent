package com.zlh.aiagent.service.law;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.zlh.aiagent.data.entity.law.CaseInfo;
import com.zlh.aiagent.data.entity.law.ContractInfo;
import com.zlh.aiagent.data.entity.law.ContractReviewProfile;
import com.zlh.aiagent.data.entity.law.PlaybookRule;
import com.zlh.aiagent.data.entity.law.RiskItem;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.enums.CallType;
import com.zlh.aiagent.jpa.law.CaseInfoRepository;
import com.zlh.aiagent.jpa.law.ContractInfoRepository;
import com.zlh.aiagent.jpa.law.PlaybookRuleRepository;
import com.zlh.aiagent.jpa.law.RiskItemRepository;
import com.zlh.aiagent.model.DeepSeekModel;
import com.zlh.aiagent.service.common.IdempotencyService;
import com.zlh.aiagent.service.common.CitationStore;
import com.zlh.aiagent.utils.MdcContext;
import com.zlh.aiagent.utils.RiskReportParser;
import com.zlh.aiagent.utils.ReviewTrace;
import com.zlh.aiagent.utils.TenantContext;
import com.zlh.aiagent.utils.TraceHeaderInterceptor;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * 合同审查主流水线。
 *
 * <p>执行顺序：
 * <ol>
 *   <li>解析合同全文（ToolsMCP）；</li>
 *   <li>Pre-playbook 规则审查 + 法条预检索；</li>
 *   <li>第二轮合规校验（确定性检查 + 法条支撑）；</li>
 *   <li>风险清洗/去重/引用校验，生成 Markdown 报告；</li>
 *   <li>合同与风险落库、导出 Word、回写 token 用量。</li>
 * </ol>
 *
 * <p>同步与 SSE 流式共用 {@code runReviewPipeline}；异步审查由
 * {ReviewTaskService} 在单线程池中调用本类，避免并发审查打满模型与内存。</p>
 */
@Slf4j
@Service
public class ContractReviewAgentService {

    //region 【A】依赖与 HTTP 客户端

    @Autowired
    private DeepSeekModel deepSeekModel;

    @Autowired
    private ContractInfoRepository contractInfoRepository;

    /** 合同审查可选关联案件：落库时保存案件 id 与名称快照 */
    @Autowired
    private CaseInfoRepository caseInfoRepository;

    @Autowired
    private RiskItemRepository riskItemRepository;

    /** Playbook 结构化规则：规则驱动审查的判据来源（风险条数/等级由它决定）。 */
    @Autowired
    private PlaybookRuleRepository playbookRuleRepository;

    /** 法条检索：审查前先做一次确定性预检索，把法条清单直接喂给模型（不再依赖模型自己“调工具”）。 */
    @Autowired
    private LawRetrievalService lawRetrievalService;

    /** 引用缓存：把预检索到的法条登记进去，前端才能用 sourceId 反查法条详情。 */
    @Autowired
    private CitationStore citationStore;

    /** SSE 受管线程池：替代裸 new Thread，避免高并发下线程无上限增长。 */
    @Autowired
    @Qualifier("sseExecutor")
    private ThreadPoolTaskExecutor sseExecutor;

    /** 审查单飞锁：同一合同在途时拒绝重复提交，避免重复执行三次模型调用。 */
    @Autowired
    private IdempotencyService idempotencyService;

    /** 审查方案：立场与强度，决定提示词口径；为空时按中立标准审查。 */
    @Autowired
    private ContractReviewProfileService reviewProfileService;

    /** agentmcp 服务地址，取配置；默认本地 8082。 */
    @Value("${agent.contract.base-url:http://localhost:8082}")
    private String agentMcpBaseUrl;

    /**
     * 访问 agentmcp 的 HTTP 客户端。
     * 必须设置超时：8082 不可达或卡死时，避免调用线程被无限期挂起。
     */
    private final RestTemplate restTemplate = buildRestTemplate();

    private static RestTemplate buildRestTemplate() {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3_000);
        factory.setReadTimeout(60_000);
        RestTemplate rt = new RestTemplate(factory);
        // 双服务联调：审查链路每次调 agentmcp 都带上同一条 traceId
        rt.getInterceptors().add(new TraceHeaderInterceptor());
        return rt;
    }

    /**
     * 法条预检索：按合规检查项逐项定向检索，每项取几条、相似度阈值。
     *
     * <p>检索粒度从“若干全局查询词”改为“每个合规检查项各检一次”，使每条检查项都有对应候选条文，
     * “风险点严格来自本地法条”才有依托；固定查询集 = 检索结果可复现，
     * 是“同样的合同两次结果不同”的根治手段之一。</p>
     */
    private static final int COMPLIANCE_PER_ITEM_TOPK = 3;
    private static final double LAW_REF_MIN_SCORE = 0.3;

    /**
     * 第二轮法条合规轮的风险块前缀。
     *
     * <p>与第一轮「风险点」（Playbook 偏离）区分开：这一轮只查“违反效力性强制性规定”
     * 与“法定必备条款严重缺失”两类硬伤，且每条必须能落到本地法条清单上，
     * 报告中单列「法律合规风险」一节对外展示。</p>
     */
    private static final String COMPLIANCE_PREFIX = "合规风险";

    /**
     * 第三轮形式与量化核对轮的风险块前缀。
     *
     * <p>这一轮由 {@link DeterministicChecker} 纯代码判定、不经过模型，结论由输入文本唯一决定，
     * 同一份合同重跑条数与内容逐字节一致；报告中单列「形式与量化核对」一节对外展示。</p>
     */
    private static final String DETERMINISTIC_PREFIX = "核对项";

    /**
     * 规则驱动的第一轮 prompt：对 Playbook 规则清单逐条判定，强制 JSON 输出。
     *
     * <p>关键约束：必须对清单中每一条规则都给出结论、不得自行增删规则——
     * 这样风险条数由规则库决定，而不是由模型随机发挥，同一份合同重审才能稳定。
     * 规则内容、等级写在清单里，模型只在命中时抽取原文、给建议与法条依据。</p>
     */
    private static final String RULE_DRIVEN_PROMPT_TEMPLATE = """
            你是律所法务审查专家。下面是【律所标准 Playbook 规则清单】与【当前待审合同】。
            请对清单中的每一条规则逐一判断：当前合同是否偏离该规则。

            【判定要求】
            1. 必须对清单中每一条规则都给出结论，一条都不能漏，也不得自行新增清单以外的规则。
            2. hit=true 表示该合同确实偏离了该条规则；hit=false 表示未偏离。
            3. originalClause 必须从合同原文原样摘录“偏离所依据的片段”，不得改写、不得编造；hit=false 时留空字符串。
            4. suggestion 给出修改建议；legalBasis 只能引用下方【参考法条清单】中已列出的法条并原样保留其 [ref:xxx] 标签，没有对应条文则留空字符串。
            5. 只输出严格 JSON，不要输出任何解释、注释或 Markdown 代码块标记。

            【输出格式】
            {"results":[{"ruleIndex":1,"hit":true,"originalClause":"原文片段","legalBasis":"... [ref:xxx]","suggestion":"修改建议"},{"ruleIndex":2,"hit":false,"originalClause":"","legalBasis":"","suggestion":""}]}

            ==================== 输入数据 ====================
            __REVIEW_POSITION__

            【律所标准 Playbook 规则清单】
            __RULE_LIST__

            【参考法条清单】
            __LAW_REF__

            【当前待审合同】
            __CONTRACT_TEXT__
            """;

    /**
     * 法条合规轮的固定清单逐条判定 prompt：与第一轮同构，强制 JSON 输出。
     *
     * <p>关键约束：必须对检查清单中每一条都给出结论、不得自行增删——
     * 这样第二轮的条数与等级同样由清单决定，模型只在命中时抽取原文、给建议与法条依据。</p>
     */
    private static final String COMPLIANCE_PROMPT_TEMPLATE = """
            你是律所合同法合规审查专家。下面是【法定合规检查清单】、【参考法条清单】与【当前待审合同】。
            请对清单中的每一条检查项逐一判断：当前合同是否命中该项法定硬伤。

            【判定要求】
            1. 必须对清单中每一条检查项都给出结论，一条都不能漏，也不得自行新增清单以外的检查项。
            2. hit=true 表示当前合同确实命中该项（构成法定硬伤）；hit=false 表示未命中（合同符合法律要求或不适用）。
            3. originalClause 必须从合同原文原样摘录“命中所依据的片段”，不得改写、不得编造；hit=false 时留空字符串。
            4. legalBasis 只能引用下方【参考法条清单】中、该检查项对应分组内已列出的法条，并原样保留其 [ref:xxx] 标签；
               分组内没有对应条文时留空字符串，严禁凭记忆编造条文号或法条名称。
            5. 只输出严格 JSON，不要输出任何解释、注释或 Markdown 代码块标记。

            【输出格式】
            {"results":[{"itemIndex":1,"hit":true,"originalClause":"原文片段","legalBasis":"... [ref:xxx]","suggestion":"修改建议"},{"itemIndex":2,"hit":false,"originalClause":"","legalBasis":"","suggestion":""}]}

            ==================== 输入数据 ====================
            __REVIEW_POSITION__

            【法定合规检查清单】
            __CHECK_LIST__

            【参考法条清单】（按检查项分组，仅可引用下列条文）
            __LAW_REF__

            【当前待审合同】
            __CONTRACT_TEXT__
            """;

    //endregion

    //region 【B】审查入口（同步 / SSE / 异步复用）

    /**
     * 供异步审查任务复用同一条流水线；单飞锁与 trace 生命周期由调用方（ReviewTaskService）管理。
     */
    ReviewPipelineResult runReviewPipeline(String filePath, Long profileId, Long caseId,
                                           String tenantId, Consumer<String> progressCallback) {
        return executeReviewPipeline(filePath, profileId, caseId, tenantId, progressCallback);
    }

    /**
     * 同步合同审查接口。
     * 返回体 = 审查报告正文（不含 token 信息，token 已落库到 ContractInfo）。
     */
    public String reviewContract(String filePath) {
        String reviewKey = IdempotencyService.key("contract-review", filePath);
        if (!idempotencyService.claim(reviewKey).acquired()) {
            log.info("[合同审查] 重复请求已拦截（同步）: file={}", filePath);
            return "该合同正在审查中，请勿重复提交";
        }
        ReviewTrace.begin("合同审查", MDC.get(ReviewTrace.TRACE_ID_KEY));
        try {
            ReviewPipelineResult result = executeReviewPipeline(filePath, (msg) -> {});
            ReviewTrace.end("mode", "sync", "riskCount", result.risks.size(),
                    "refCount", countRefIds(result.risks),
                    "tokenIn", result.promptTokens, "tokenOut", result.completionTokens);
            return result.content;
        } catch (Exception e) {
            log.error("同步合同审查失败", e);
            ReviewTrace.error("同步审查异常", e);
            ReviewTrace.clear();
            return "审查失败: " + e.getMessage();
        } finally {
            idempotencyService.release(reviewKey);
        }
    }

    /**
     * 流式合同审查接口（SSE）。
     * result 事件里带 token 与结构化风险列表，前端可以直接展示。
     */
    public void reviewContractWithStream(String filePath, SseEmitter emitter) {
        reviewContractWithStream(filePath, null, null, emitter);
    }

    public void reviewContractWithStream(String filePath, Long profileId, SseEmitter emitter) {
        reviewContractWithStream(filePath, profileId, null, emitter);
    }

    public void reviewContractWithStream(String filePath, Long profileId, Long caseId,
                                         SseEmitter emitter) {
        reviewContractWithStream(filePath, profileId, caseId, TenantContext.current(), emitter);
    }

    public void reviewContractWithStream(String filePath, Long profileId, Long caseId, String tenantId,
                                         SseEmitter emitter) {
        // ThreadLocal 不会传播到 sseExecutor 线程，租户必须在请求线程取好后显式传入
        String tenant = tenantId == null || tenantId.isBlank() ? TenantContext.DEFAULT_TENANT : tenantId;
        // 单飞：同一文件在途审查时拒绝重复提交（合同审查耗时且会重复调用三次模型）
        String reviewKey = IdempotencyService.key("contract-review", filePath);
        if (!idempotencyService.claim(reviewKey).acquired()) {
            log.info("[合同审查] 重复请求已拦截（流式）: file={}", filePath);
            try {
                emitter.send(SseEmitter.event().name("error").data("该合同正在审查中，请勿重复提交"));
                emitter.complete();
            } catch (Exception ignore) {}
            return;
        }
        // 在请求线程取出父 traceId，带进异步审查线程，保证“一次请求 = 一个 traceId”
        String parentTraceId = MDC.get(ReviewTrace.TRACE_ID_KEY);
        try {
            sseExecutor.execute(() -> {
                ReviewTrace.begin("合同审查", parentTraceId);
                try {
                ReviewPipelineResult result = executeReviewPipeline(filePath, profileId, caseId, tenant, (msg) -> {
                    try {
                        emitter.send(SseEmitter.event().name("progress").data(msg));
                    } catch (Exception e) {
                        log.warn("SSE 进度推送失败: {}", e.getMessage());
                    }
                });

                Map<String, Object> payload = new HashMap<>();
                payload.put("fileName", result.fileName);
                payload.put("content", result.content);
                payload.put("promptTokens", result.promptTokens);
                payload.put("completionTokens", result.completionTokens);
                payload.put("totalTokens", result.promptTokens + result.completionTokens);
                // ★ 结构化风险清单：前端可直接渲染风险卡片、定位合同原文
                payload.put("risks", result.risks);
                payload.put("contractId", result.contractId);
                payload.put("profileName", result.profileName);
                // ★ 与后端追溯日志一一对应：前端可据此在后端定位本次审查的全链路
                payload.put("traceId", ReviewTrace.current());

                emitter.send(SseEmitter.event().name("result").data(payload));
                emitter.complete();

                ReviewTrace.end("mode", "stream", "riskCount", result.risks.size(),
                        "refCount", countRefIds(result.risks),
                        "tokenIn", result.promptTokens, "tokenOut", result.completionTokens,
                        "file", result.fileName);
            } catch (Exception e) {
                log.error("流式审查失败", e);
                ReviewTrace.error("流式审查异常", e);
                ReviewTrace.clear();
                try {
                    emitter.send(SseEmitter.event().name("error").data(e.getMessage()));
                    emitter.complete();
                } catch (Exception ignore) {}
            } finally {
                // 审查结束释放单飞锁：同一合同后续允许重新审查
                idempotencyService.release(reviewKey);
            }
            });
        } catch (RejectedExecutionException ree) {
            // 线程池拒绝：释放单飞锁，允许客户端稍后重试
            idempotencyService.release(reviewKey);
            log.warn("SSE 线程池已满，拒绝合同审查请求: file={}", filePath);
            try {
                emitter.send(SseEmitter.event().name("error").data("系统繁忙，请稍后重试"));
                emitter.complete();
            } catch (Exception ignore) {}
        }
    }

    //endregion

    //region 【C】核心审查流水线

    // =========================================================================================
    // 核心公共流水线：统一编排、双轮审查、token 累加、落库、导出
    // =========================================================================================
    private ReviewPipelineResult executeReviewPipeline(String filePath, Consumer<String> progressCallback) {
        return executeReviewPipeline(filePath, null, null, progressCallback);
    }

    private ReviewPipelineResult executeReviewPipeline(String filePath, Long profileId,
                                                       Consumer<String> progressCallback) {
        return executeReviewPipeline(filePath, profileId, null, progressCallback);
    }

    private ReviewPipelineResult executeReviewPipeline(String filePath, Long profileId, Long caseId,
                                                       Consumer<String> progressCallback) {
        return executeReviewPipeline(filePath, profileId, caseId, TenantContext.current(), progressCallback);
    }

    private ReviewPipelineResult executeReviewPipeline(String filePath, Long profileId, Long caseId,
                                                       String tenantId, Consumer<String> progressCallback) {
        // 流水线入口对齐 traceId：若 MDC 被上游组件清空、但追溯上下文仍在，这里自愈
        MdcContext.ensure();
        String tenant = tenantId == null || tenantId.isBlank() ? TenantContext.DEFAULT_TENANT : tenantId;
        ContractReviewProfile profile = null;
        if (profileId != null) {
            profile = reviewProfileService.get(profileId);
            if (profile == null) {
                throw new IllegalArgumentException("审查方案不存在: " + profileId);
            }
        }
        CaseInfo caseInfo = null;
        if (caseId != null) {
            caseInfo = caseInfoRepository.findByIdAndTenantId(caseId, tenant)
                    .orElseThrow(() -> new IllegalArgumentException("关联案件不存在: " + caseId));
        }
        String positionBlock = reviewProfileService.buildPositionBlock(profile);
        String positionLabel = reviewProfileService.labelOf(profile);
        // 0. token 累加器：整条流水线共用，三次大模型调用都往里累加
        int[] tokenAcc = new int[]{0, 0};
        // 未判定规则提示：覆盖度补判后仍未返回的规则，会在结论段留痕，不静默当作“无风险”
        String undeterminedNote = "";

        // 1. 读文件
        progressCallback.accept("开始解析合同...");
        long tRead = ReviewTrace.mark();
        String contractText = restTemplate.postForObject(
                agentMcpBaseUrl + "/api/contract/read", Map.of("relativePath", filePath), String.class);
        if (contractText == null || contractText.startsWith("文件不存在")) {
            throw new RuntimeException("读取合同失败");
        }
        ReviewTrace.span("预处理·读文件", tRead, "file", filePath, "chars", contractText.length());

        // 2. 切分条款
        progressCallback.accept("合同解析完毕，正在进行结构化切分...");
        long tSplit = ReviewTrace.mark();
        Map<String, String> clausesMap = restTemplate.exchange(
                agentMcpBaseUrl + "/api/contract/split",
                HttpMethod.POST,
                new HttpEntity<>(Map.of("contractText", contractText)),
                new ParameterizedTypeReference<Map<String, String>>() {}
        ).getBody();
        StringBuilder clausesText = new StringBuilder();
        if (clausesMap != null) {
            clausesMap.forEach((type, text) -> clausesText.append("### ").append(type).append("\n").append(text).append("\n\n"));
        }
        ReviewTrace.span("预处理·切条款", tSplit,
                "clauseTypes", clausesMap == null ? 0 : clausesMap.size(), "chars", clausesText.length());

        // 3. 加载 Playbook：优先结构化规则（规则驱动，条数/等级可复算）；未配置时退回 MCP 文本
        progressCallback.accept("条款切分完成，正在加载律所 Playbook 规则...");
        String contractType = "采购合同";
        List<PlaybookRule> playbookRules = loadPlaybookRules(contractType);
        String playbookVersion = PlaybookRuleReviewer.fingerprint(playbookRules);
        boolean ruleDriven = !playbookRules.isEmpty();
        String playbookText = ruleDriven ? null : restTemplate.postForObject(
                agentMcpBaseUrl + "/api/contract/playbook", Map.of("contractType", contractType), String.class);
        log.info("[合同审查] Playbook 加载完成: ruleDriven={}, 规则数={}, 版本指纹={}",
                ruleDriven, playbookRules.size(), playbookVersion);
        ReviewTrace.stage("判据·加载Playbook", "contractType", contractType, "ruleDriven", ruleDriven,
                "ruleCount", playbookRules.size(), "version", playbookVersion);

        // 3.5 预检索法条清单：按合规检查项逐项定向检索（确定性 RAG，替代此前“让模型自己调 findRelatedLaws”的假调用）
        progressCallback.accept("正在检索相关法条，作为本次审查的法律依据...");
        // 固定合规检查清单：第二轮法条合规轮的唯一判据，条数与等级由它决定
        List<ComplianceChecker.CheckItem> checkItems = ComplianceChecker.defaultCheckList();
        String complianceVersion = ComplianceChecker.fingerprint(checkItems);
        // 每一项各检索一组候选法条；再合并去重作为全局清单（第一轮与引用缓存共用）
        long tLawRef = ReviewTrace.mark();
        Map<String, List<RetrievedClause>> itemRefs = retrieveLawRefsByItem(checkItems);
        List<RetrievedClause> lawRefs = flattenLawRefs(itemRefs);
        String lawRefBlock = buildLawRefBlock(lawRefs);                       // 第一轮用：扁平清单
        String groupedLawRef = buildGroupedLawRefBlock(checkItems, itemRefs); // 第二轮用：按检查项分组
        if (citationStore != null) {
            try {
                citationStore.registerAll(lawRefs);   // 登记引用缓存，供前端按 sourceId 反查法条详情
            } catch (Exception e) {
                log.warn("登记法条引用缓存失败: {}", e.getMessage());
            }
        }
        log.info("合同审查法条预检索完成: 检查项={}, 清单指纹={}, 去重法条={} 条",
                checkItems.size(), complianceVersion, lawRefs.size());
        ReviewTrace.span("检索·法条清单", tLawRef, "checkItems", checkItems.size(),
                "lawRefCount", lawRefs.size(), "version", complianceVersion, "refIds", joinRefIds(lawRefs, 30));

        // ==================== 第一轮：专审 Playbook ====================
        progressCallback.accept("第一轮审查：AI 正在逐条比对 Playbook 红线...");
        long tRound1 = ReviewTrace.mark();
        List<RiskItem> playbookRiskItems;
        String playbookRisks;
        if (ruleDriven) {
            // 规则驱动：逐条规则判定，条数与等级由规则库决定，模型只负责抽取原文与措辞
            String ruleList = PlaybookRuleReviewer.renderRuleList(playbookRules);
            String ruleDrivenPrompt = RULE_DRIVEN_PROMPT_TEMPLATE
                    .replace("__REVIEW_POSITION__", positionBlock)
                    .replace("__RULE_LIST__", ruleList)
                    .replace("__LAW_REF__", lawRefBlock)
                    .replace("__CONTRACT_TEXT__", clausesText.toString());
            ChatRequest reviewReq1 = ChatRequest.builder()
                    .messages(java.util.List.of(SystemMessage.from("你是法务审查员，逐条判定并只输出严格 JSON。"),
                            UserMessage.from(ruleDrivenPrompt)))
                    .build();
            ChatResponse resp1 = deepSeekModel.doChat(reviewReq1, CallType.CONTRACT_REVIEW, null);
            accumulate(tokenAcc, resp1);
            String raw1 = resp1.aiMessage().text();
            List<PlaybookRuleReviewer.Judgement> judgements = PlaybookRuleReviewer.parse(raw1, playbookRules);
            if (judgements != null) {
                // ★ 覆盖度校验：清单里有、模型没返回的规则视为“漏判”，只对漏判规则单独补判一轮，
                //   避免“模型少返回一条 → 少一条风险”，让条数真正由规则集决定。
                List<PlaybookRule> missing = PlaybookRuleReviewer.findMissing(playbookRules, judgements);
                if (!missing.isEmpty()) {
                    log.warn("[规则驱动审查] 首轮模型漏返回 {} 条规则，触发覆盖度补判", missing.size());
                    List<PlaybookRuleReviewer.Judgement> extra =
                            retryMissingRules(missing, lawRefBlock, clausesText.toString(), positionBlock, tokenAcc);
                    judgements.addAll(extra);
                    // 二次补判后仍缺的：记为“未判定”，留痕，不静默当成“无风险”
                    List<PlaybookRule> stillMissing = PlaybookRuleReviewer.findMissing(playbookRules, judgements);
                    if (!stillMissing.isEmpty()) {
                        StringBuilder mk = new StringBuilder();
                        for (PlaybookRule r : stillMissing) {
                            if (!mk.isEmpty()) mk.append("、");
                            mk.append(PlaybookRuleReviewer.normalizeRuleKey(r));
                        }
                        undeterminedNote = "> 注：本次有 " + stillMissing.size()
                                + " 条 Playbook 规则未能完成判定（" + mk + "），已记为「未判定」，"
                                + "未计入风险统计，建议人工复核该部分条款。";
                        log.warn("[规则驱动审查] 补判后仍有 {} 条规则未判定（按未判定处理）: {}",
                                stillMissing.size(), mk);
                    }
                }
                playbookRiskItems = PlaybookRuleReviewer.toRiskItems(judgements, playbookVersion);
                playbookRisks = PlaybookRuleReviewer.toMarkdown(judgements);
                log.info("[规则驱动审查] 规则数={}, 命中={}, 规则集指纹={}",
                        playbookRules.size(), PlaybookRuleReviewer.hitCount(judgements), playbookVersion);
            } else {
                // 模型未按 JSON 返回：按自由文本兜底，仍标 playbook 来源，不阻断审查
                log.warn("[规则驱动审查] 逐条判定解析失败，按自由文本兜底");
                playbookRisks = normalizeRiskBlocks(raw1, "风险点");
                playbookRiskItems = RiskReportParser.parse(playbookRisks, "风险点", "playbook");
                for (RiskItem it : playbookRiskItems) {
                    it.setRuleSetVersion(playbookVersion);
                }
            }
        } else {
            // 未配置结构化规则：退回 MCP 文本 + 自由文本审查（保留原有能力）
            PlaybookRoundResult legacy =
                    legacyPlaybookRound(playbookText, lawRefBlock, clausesText.toString(), positionBlock, tokenAcc);
            playbookRisks = legacy.risksMarkdown;
            playbookRiskItems = legacy.riskItems;
        }
        ReviewTrace.span("输出·第一轮Playbook", tRound1, "riskItems", playbookRiskItems.size(),
                "version", playbookVersion, "refIds", joinRiskRefIds(playbookRiskItems));

        // ==================== 第二轮：法条合规轮（固定清单逐条判定，对外展示） ====================
        // 定位：以本地法条清单为唯一判据，只查“法定硬伤”。
        // 与第一轮同构：对固定检查清单逐条判定，命中几条就是几条，模型不能自行增删。
        progressCallback.accept("第二轮审查：法定合规逐条校验...");
        long tRound2 = ReviewTrace.mark();
        String compliancePrompt = COMPLIANCE_PROMPT_TEMPLATE
                .replace("__REVIEW_POSITION__", positionBlock)
                .replace("__CHECK_LIST__", ComplianceChecker.renderCheckList(checkItems))
                .replace("__LAW_REF__", groupedLawRef)
                .replace("__CONTRACT_TEXT__", clausesText.toString());

        ChatRequest reviewReq2 = ChatRequest.builder()
                .messages(java.util.List.of(
                        SystemMessage.from("你是合同法合规审查专家，逐条判定并只输出严格 JSON。"),
                        UserMessage.from(compliancePrompt)))
                .build();
        ChatResponse resp2 = deepSeekModel.doChat(reviewReq2, CallType.CONTRACT_REVIEW, null);
        accumulate(tokenAcc, resp2);
        String raw2 = resp2.aiMessage().text();
        List<ComplianceChecker.Judgement> compJudgements = ComplianceChecker.parse(raw2, checkItems);
        String complianceRisks;
        if (compJudgements != null) {
            // ★ 覆盖度校验（与第一轮同构）：清单里有、模型没返回的条目单独补判一轮
            List<ComplianceChecker.CheckItem> missingItems =
                    ComplianceChecker.findMissing(checkItems, compJudgements);
            if (!missingItems.isEmpty()) {
                log.warn("[法条合规轮] 首轮模型漏返回 {} 条检查项，触发覆盖度补判", missingItems.size());
                List<ComplianceChecker.Judgement> extra =
                        retryMissingCompliance(missingItems, groupedLawRef, clausesText.toString(), positionBlock, tokenAcc);
                compJudgements.addAll(extra);
            }
            complianceRisks = ComplianceChecker.toMarkdown(compJudgements);
            log.info("[法条合规轮] 检查项={}, 命中={}, 清单指纹={}",
                    checkItems.size(), ComplianceChecker.hitCount(compJudgements), complianceVersion);
        } else {
            // 模型未按 JSON 返回：按自由文本兜底，硬校验仍会剔除无 [ref:] 依据的条目
            log.warn("[法条合规轮] 逐条判定解析失败，按自由文本兜底");
            complianceRisks = raw2;
        }
        ReviewTrace.span("输出·第二轮合规", tRound2, "itemCount", checkItems.size(),
                "hit", compJudgements == null ? -1 : ComplianceChecker.hitCount(compJudgements),
                "version", complianceVersion, "refIds", joinRefIds(lawRefs, 20));

        // ==================== 第三轮：形式与量化核对（纯代码判定，不消耗 token） ====================
        // 定位：把可由代码客观判定的“形式要件 / 量化条款”从模型手里收回。
        // 命中即产出、结论由输入文本唯一决定——这一环的条数 / 标题 / 等级 100% 可复算。
        // 注：形式要件（签章、日期）多位于全文尾部，故本轮回用全文 contractText，而非切分后的条款文本。
        progressCallback.accept("第三轮核对：形式要件与量化条款校验...");
        long tRound3 = ReviewTrace.mark();
        List<DeterministicChecker.Rule> detRules = DeterministicChecker.defaultRules();
        String deterministicVersion = DeterministicChecker.fingerprint(detRules);
        Map<String, List<RetrievedClause>> detRefsByRule = retrieveLawRefsByRule(detRules);
        Map<String, String> detRefByRule = pickTopRefByRule(detRefsByRule);
        if (citationStore != null) {
            try {
                citationStore.registerAll(flattenLawRefs(detRefsByRule));
            } catch (Exception e) {
                log.warn("登记核对轮法条引用缓存失败: {}", e.getMessage());
            }
        }
        List<DeterministicChecker.Finding> detFindings = DeterministicChecker.check(contractText, detRules);
        String deterministicRisks = DeterministicChecker.toMarkdown(detFindings, detRefByRule);
        log.info("[形式量化核对] 规则={}, 命中={}, 判据指纹={}",
                detRules.size(), DeterministicChecker.hitCount(detFindings), deterministicVersion);
        ReviewTrace.span("核对·第三轮形式量化", tRound3, "ruleCount", detRules.size(),
                "hit", DeterministicChecker.hitCount(detFindings), "version", deterministicVersion,
                "refIds", joinRefIds(flattenLawRefs(detRefsByRule), 20));

        // ==================== 组装最终结果 ====================
        progressCallback.accept("两轮审查完成，正在生成最终报告...");
        long tAssemble = ReviewTrace.mark();
        // 归一 + 跨轮去重：第一轮（Playbook 偏离）优先保留，第二轮同名的合规风险自动并入
        Set<String> seenTitles = new HashSet<>();
        String playbookNorm = dedupeRiskBlocks(playbookRisks, "风险点", seenTitles);
        String complianceNorm = dedupeRiskBlocks(
                normalizeRiskBlocks(complianceRisks, COMPLIANCE_PREFIX), COMPLIANCE_PREFIX, seenTitles);

        // ★ 合规轮硬校验：只保留能在本地法条清单里找到 [ref:xxx] 依据的条目；
        //   无依据（refIds 为空）一律剔除，报告正文、落库、下发三处都基于这份过滤后的文本，保证一致。
        String complianceValid = filterBlocksWithRef(complianceNorm, COMPLIANCE_PREFIX);
        ReviewTrace.stage("校验·合规过滤", "before", countBlocks(complianceNorm, COMPLIANCE_PREFIX),
                "after", countBlocks(complianceValid, COMPLIANCE_PREFIX));
        // 第三轮：代码判定结果轮内天然无重复，仅需与前面两轮做跨轮去重
        String deterministicNorm = dedupeRiskBlocks(deterministicRisks, DETERMINISTIC_PREFIX, seenTitles);

        String reviewContent = formatFinalReport(playbookNorm, complianceValid, deterministicNorm,
                undeterminedNote, positionLabel);

        // ★ 结构化风险：第一轮全部保留；第二轮仅保留通过硬校验（有本地法条依据）的合规项
        List<RiskItem> risks = new ArrayList<>(playbookRiskItems);
        if (compJudgements != null) {
            // 与报告正文严格对齐：只有标题出现在过滤后文本里的命中项才下发/落库
            Set<String> validTitles = validBlockTitles(complianceValid, COMPLIANCE_PREFIX);
            for (RiskItem it : ComplianceChecker.toRiskItems(compJudgements, complianceVersion)) {
                if (validTitles.contains(normKey(it.getTitle()))) {
                    risks.add(it);
                }
            }
        } else {
            risks.addAll(RiskReportParser.parse(complianceValid, COMPLIANCE_PREFIX, "compliance"));
        }
        // 第三轮：代码判定项直接并入；与报告正文同样以“标题出现在去重后文本里”为准
        Set<String> detValidTitles = validBlockTitles(deterministicNorm, DETERMINISTIC_PREFIX);
        for (RiskItem it : DeterministicChecker.toRiskItems(detFindings, detRefByRule, deterministicVersion)) {
            if (detValidTitles.contains(normKey(it.getTitle()))) {
                risks.add(it);
            }
        }

        String baseName = filePath;
        int dotIdx = filePath.lastIndexOf('.');
        if (dotIdx > 0) baseName = filePath.substring(0, dotIdx);
        String timestamp = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        String fileName = baseName + "_审查报告_" + timestamp + ".docx";

        // 落库（内部有第三次 doChat，会继续累加到 tokenAcc）
        ContractInfo info = extractAndSaveContractInfo(filePath, contractText, fileName, tokenAcc,
                playbookVersion, profile, caseInfo, tenant);
        saveRiskItems(info, filePath, risks);

        // 4. 导出 Word
        long tPersist = ReviewTrace.mark();
        restTemplate.postForObject(
                agentMcpBaseUrl + "/api/contract/export", Map.of("fileName", fileName, "content", reviewContent), String.class);

        log.info("合同审查完成: file={}, tokens(in/out/total)={}/{}/{}, 风险项={}",
                filePath, tokenAcc[0], tokenAcc[1], tokenAcc[0] + tokenAcc[1], risks.size());
        ReviewTrace.span("组装·报告", tAssemble, "riskItems", risks.size(),
                "refCount", countRefIds(risks), "file", fileName);
        ReviewTrace.span("落库·导出", tPersist, "riskItems", risks.size(), "file", fileName);

        return new ReviewPipelineResult(fileName, reviewContent, tokenAcc[0], tokenAcc[1], risks,
                info == null ? null : info.getId(),
                profile == null ? positionLabel : profile.getName());
    }

    /** 追溯辅助：把检索结果里的 sourceId 拼成一段引用标识串（限长，避免日志过大）。 */
    private static String joinRefIds(List<RetrievedClause> list, int limit) {
        if (list == null || list.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (RetrievedClause r : list) {
            if (r == null || r.getSourceId() == null) {
                continue;
            }
            if (n >= limit) {
                sb.append(",…");
                break;
            }
            if (n > 0) {
                sb.append(",");
            }
            sb.append(r.getSourceId());
            n++;
        }
        return sb.toString();
    }

    /** 追溯辅助：把风险项的 refIds 拼成一段引用标识串（逗号改 ^，避免与外层分隔冲突）。 */
    private static String joinRiskRefIds(List<RiskItem> risks) {
        if (risks == null || risks.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (RiskItem r : risks) {
            if (r == null || r.getRefIds() == null || r.getRefIds().isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(";");
            }
            sb.append(r.getRefIds().replace(",", "^"));
        }
        return sb.toString();
    }

    /** 追溯辅助：统计风险清单里去重后的引用 id 总数（即“本次审查共挂了多少条法条依据”）。 */
    private static int countRefIds(List<RiskItem> risks) {
        if (risks == null) {
            return 0;
        }
        Set<String> ids = new LinkedHashSet<>();
        for (RiskItem r : risks) {
            if (r == null || r.getRefIds() == null) {
                continue;
            }
            for (String s : r.getRefIds().split(",")) {
                if (!s.isBlank()) {
                    ids.add(s.trim());
                }
            }
        }
        return ids.size();
    }

    /**
     * 读取结构化 Playbook 规则（规则驱动审查的判据来源）。
     *
     * <p>读取失败或无规则时返回空列表，由调用方退回 MCP 文本流程，不阻断审查。</p>
     */
    //endregion

    //region 【D】Playbook 规则审查

    /**
     * 按合同类型加载结构化 Playbook 规则；没有规则时退化为开放式审查。
     */
    private List<PlaybookRule> loadPlaybookRules(String contractType) {
        try {
            List<PlaybookRule> rules = playbookRuleRepository.findByContractTypeOrderByRuleKey(contractType);
            return rules == null ? List.of() : rules;
        } catch (Exception e) {
            log.warn("[合同审查] 读取结构化 Playbook 规则失败，将退回 MCP 文本流程: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 覆盖度补判：第一轮模型漏返回若干规则时，只对这些“漏判规则”再判一次。
     *
     * <p>只传漏判的规则子集（不是重跑全量），命中结果与首轮合并，
     * 使风险条数真正由“命中规则数”决定，不受模型单次输出完整性的影响。
     * 补判失败返回空列表，由调用方记为“未判定”，不静默当作“无风险”。</p>
     */
    private List<PlaybookRuleReviewer.Judgement> retryMissingRules(List<PlaybookRule> missing,
                                                                   String lawRefBlock, String contractClauses,
                                                                   String positionBlock, int[] tokenAcc) {
        try {
            String ruleList = PlaybookRuleReviewer.renderRuleList(missing);
            String prompt = RULE_DRIVEN_PROMPT_TEMPLATE
                    .replace("__REVIEW_POSITION__", positionBlock)
                    .replace("__RULE_LIST__", ruleList)
                    .replace("__LAW_REF__", lawRefBlock)
                    .replace("__CONTRACT_TEXT__", contractClauses);
            ChatRequest req = ChatRequest.builder()
                    .messages(java.util.List.of(
                            SystemMessage.from("你是法务审查员，逐条判定并只输出严格 JSON。"),
                            UserMessage.from(prompt)))
                    .build();
            ChatResponse resp = deepSeekModel.doChat(req, CallType.CONTRACT_REVIEW, null);
            accumulate(tokenAcc, resp);
            List<PlaybookRuleReviewer.Judgement> extra =
                    PlaybookRuleReviewer.parse(resp.aiMessage().text(), missing);
            return extra == null ? java.util.List.of() : extra;
        } catch (Exception e) {
            log.warn("[规则驱动审查] 覆盖度补判失败: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 兼容路径：未配置结构化规则时，用 MCP 文本 + 自由文本 prompt 完成第一轮审查。
     */
    private PlaybookRoundResult legacyPlaybookRound(String playbookText, String lawRefBlock,
                                                    String contractClauses, String positionBlock,
                                                    int[] tokenAcc) {
        String playbookPromptTemplate = """
            你是一个严苛的律所法务审查专家。
            请严格比对【律所标准 Playbook】和【当前待审合同】，找出所有偏离。
            无论是否发现偏离，你必须按以下格式输出，且只能输出偏离 Playbook 的内容：
            
            ### 风险点：XXX【风险等级】
            （必须把【风险等级】替换为【高风险】【中风险】【低风险】之一）
            - **原合同条款**：...
            - **标准要求**：...
            - **法律依据**：只能引用下方【参考法条清单】中已列出的法条，并原样保留其 [ref:xxx] 标签
            - **修改建议**：...
            
            ==================== 输入数据 ====================
            __REVIEW_POSITION__

            【参考法条清单】
            __LAW_REF__

            【律所标准 Playbook】
            __PLAYBOOK_TEXT__
            
            【当前待审合同】
            __CONTRACT_TEXT__
            """;
        String playbookPrompt = playbookPromptTemplate
                .replace("__REVIEW_POSITION__", positionBlock)
                .replace("__PLAYBOOK_TEXT__", playbookText)
                .replace("__LAW_REF__", lawRefBlock)
                .replace("__CONTRACT_TEXT__", contractClauses);

        ChatRequest reviewReq = ChatRequest.builder()
                .messages(java.util.List.of(SystemMessage.from("你是法务审查员，严格按格式输出。"),
                        UserMessage.from(playbookPrompt)))
                .build();
        ChatResponse resp = deepSeekModel.doChat(reviewReq, CallType.CONTRACT_REVIEW, null);
        accumulate(tokenAcc, resp);
        String risksMarkdown = normalizeRiskBlocks(resp.aiMessage().text(), "风险点");
        List<RiskItem> items = RiskReportParser.parse(risksMarkdown, "风险点", "playbook");
        return new PlaybookRoundResult(risksMarkdown, items);
    }

    /** 第一轮（Playbook 偏离）产物：报告正文片段 + 结构化风险项。 */
    private static class PlaybookRoundResult {
        final String risksMarkdown;
        final List<RiskItem> riskItems;

        PlaybookRoundResult(String risksMarkdown, List<RiskItem> riskItems) {
            this.risksMarkdown = risksMarkdown;
            this.riskItems = riskItems;
        }
    }

    /**
     * 将两轮审查结果拼装成最终的稳定格式。
     *
     * <p>第二节 Playbook 偏离（第一轮），第三节法律合规风险（第二轮，仅含本地法条清单可支撑的条目）；
     * 入参均需为已 normalize、且合规部分已通过 {@link #filterBlocksWithRef} 过滤的文本。</p>
     */
    //endregion

    //region 【E】报告生成与风险块清洗

    /**
     * 合并两轮风险，生成最终 Markdown 审查报告（标题、结论、风险明细、法条依据）。
     */
    private String formatFinalReport(String playbookRisks, String complianceRisks,
                                     String deterministicRisks, String undeterminedNote,
                                     String positionLabel) {
        int playbookCount = countBlocks(playbookRisks, "#### 风险点：");
        int complianceCount = countBlocks(complianceRisks, "#### " + COMPLIANCE_PREFIX + "：");
        int deterministicCount = countBlocks(deterministicRisks, "#### " + DETERMINISTIC_PREFIX + "：");

        StringBuilder sb = new StringBuilder();
        sb.append("审查立场：").append(positionLabel == null ? "中立 · 标准审查" : positionLabel).append("\n\n");
        sb.append("## 一、审查结论\n\n");
        sb.append("经审查，系统共发现 **").append(playbookCount + complianceCount + deterministicCount)
                .append("** 项风险：")
                .append("偏离 Playbook 标准 **").append(playbookCount).append("** 项，")
                .append("法律合规风险 **").append(complianceCount).append("** 项，")
                .append("形式与量化问题 **").append(deterministicCount).append("** 项。\n\n");
        if (undeterminedNote != null && !undeterminedNote.isBlank()) {
            sb.append(undeterminedNote.trim()).append("\n\n");
        }

        sb.append("## 二、Playbook 偏离风险\n\n");
        if (playbookCount == 0) {
            sb.append("未发现偏离 Playbook 标准的问题。\n\n");
        } else {
            sb.append(playbookRisks.trim()).append("\n\n");
        }

        sb.append("## 三、法律合规风险\n\n");
        if (complianceCount == 0) {
            sb.append("未发现法定合规风险。\n\n");
        } else {
            sb.append(complianceRisks.trim()).append("\n\n");
        }

        sb.append("## 四、形式与量化核对\n\n");
        if (deterministicCount == 0) {
            sb.append("合同形式要件与量化条款未发现问题。\n\n");
        } else {
            sb.append(deterministicRisks.trim()).append("\n\n");
        }

        sb.append("---\n*注：以上分析仅供参考，不构成正式法律意见。*\n");
        return sb.toString();
    }

    private String normalizeRiskBlocks(String raw, String prefix) {
        if (raw == null || raw.isBlank()) return "";
        String cleaned = raw.replaceAll("(?m)^#+\\s*", "").trim();
        cleaned = cleaned.replaceAll(prefix + "\\s*\\d+\\s*：", prefix + "：");

        StringBuilder result = new StringBuilder();
        String[] lines = cleaned.split("\n");
        boolean inBlock = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith(prefix + "：")) {
                if (inBlock) result.append("\n");
                String title = trimmed;
                if (!title.contains("（HIGH）") && !title.contains("（MEDIUM）")
                        && !title.contains("（LOW）") && !title.contains("(HIGH)")
                        && !title.contains("(MEDIUM)") && !title.contains("(LOW)")
                        && !title.contains("高风险") && !title.contains("中风险") && !title.contains("低风险")) {
                    title = title + "【中风险】";
                }
                result.append("#### ").append(title).append("\n");
                inBlock = true;
            } else {
                result.append(line).append("\n");
            }
        }
        return result.toString().trim();
    }

    /**
     * 按合规检查项逐项定向检索本地法条。
     *
     * <p>返回 key = 检查项 key、value = 该条目对应的候选法条列表。每项独立检索，
     * 使每条检查项都有可引用的本地条文；检索失败（如向量库不可用）只记日志、
     * 该项候选为空，不阻断审查。</p>
     */
    //endregion

    //region 【F】法条预检索与引用块构建

    /**
     * 按合规检查项批量检索法条，供第二轮校验引用；结果按检查项分组。
     */
    private Map<String, List<RetrievedClause>> retrieveLawRefsByItem(List<ComplianceChecker.CheckItem> items) {
        Map<String, List<RetrievedClause>> map = new LinkedHashMap<>();
        if (items == null) {
            return map;
        }
        for (ComplianceChecker.CheckItem it : items) {
            try {
                List<RetrievedClause> part =
                        lawRetrievalService.searchClauses(it.lawQuery, COMPLIANCE_PER_ITEM_TOPK, LAW_REF_MIN_SCORE);
                map.put(it.key, part == null ? List.of() : part);
            } catch (Exception e) {
                log.warn("[合同审查] 法条定向检索失败 key={} msg={}", it.key, e.getMessage());
                map.put(it.key, List.of());
            }
        }
        return map;
    }

    /**
     * 第三轮：按确定性规则逐条定向检索本地法条。
     *
     * <p>与 {@code retrieveLawRefsByItem} 同构，区别只是判据换成 {@link DeterministicChecker} 的规则集；
     * 命中项的“法律依据”取该规则检索结果的 Top1（见 {@link #pickTopRefByRule}），由代码选取而非模型决定。</p>
     */
    private Map<String, List<RetrievedClause>> retrieveLawRefsByRule(List<DeterministicChecker.Rule> rules) {
        Map<String, List<RetrievedClause>> map = new LinkedHashMap<>();
        if (rules == null) {
            return map;
        }
        for (DeterministicChecker.Rule r : rules) {
            try {
                List<RetrievedClause> part =
                        lawRetrievalService.searchClauses(r.lawQuery, COMPLIANCE_PER_ITEM_TOPK, LAW_REF_MIN_SCORE);
                map.put(r.key, part == null ? List.of() : part);
            } catch (Exception e) {
                log.warn("[形式量化核对] 法条定向检索失败 key={} msg={}", r.key, e.getMessage());
                map.put(r.key, List.of());
            }
        }
        return map;
    }

    /** 每条规则取检索结果 Top1，渲染成“《法名》条号 [ref:id]”，作为该命中项的法律依据。 */
    private Map<String, String> pickTopRefByRule(Map<String, List<RetrievedClause>> refsByRule) {
        Map<String, String> map = new HashMap<>();
        if (refsByRule == null) {
            return map;
        }
        for (Map.Entry<String, List<RetrievedClause>> e : refsByRule.entrySet()) {
            List<RetrievedClause> list = e.getValue();
            if (list == null || list.isEmpty()) {
                continue;
            }
            RetrievedClause c = list.get(0);
            if (c == null || c.getSourceId() == null) {
                continue;
            }
            StringBuilder sb = new StringBuilder();
            if (c.getLawName() != null && !c.getLawName().isBlank()) {
                sb.append(c.getLawName().trim()).append(" ");
            }
            if (c.getArticleNo() != null && !c.getArticleNo().isBlank()) {
                sb.append(c.getArticleNo().trim());
            }
            String head = sb.toString().trim();
            if (head.isEmpty()) {
                continue;
            }
            map.put(e.getKey(), head + " [ref:" + c.getSourceId() + "]");
        }
        return map;
    }

    /** 各组候选按 sourceId 合并去重，作为全局法条清单（第一轮与引用缓存共用）。 */
    private List<RetrievedClause> flattenLawRefs(Map<String, List<RetrievedClause>> itemRefs) {
        Map<String, RetrievedClause> unique = new LinkedHashMap<>();
        if (itemRefs != null) {
            for (List<RetrievedClause> part : itemRefs.values()) {
                if (part == null) continue;
                for (RetrievedClause c : part) {
                    if (c != null && c.getSourceId() != null) {
                        unique.putIfAbsent(c.getSourceId(), c);
                    }
                }
            }
        }
        return new ArrayList<>(unique.values());
    }

    /**
     * 把“按检查项分组的候选法条”渲染成文本块：每个检查项列出其可用条文（带 [ref:id]）。
     *
     * <p>模型逐条判定时只能从对应分组的条文中引用，从而保证“每条合规风险都落到本地法条”。
     * 某组检索不到条文时，明确提示“请勿编造、无法支撑则输出 hit=false”。</p>
     */
    private String buildGroupedLawRefBlock(List<ComplianceChecker.CheckItem> items,
                                           Map<String, List<RetrievedClause>> itemRefs) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        boolean any = false;
        for (ComplianceChecker.CheckItem it : items) {
            List<RetrievedClause> part = itemRefs == null ? null : itemRefs.get(it.key);
            sb.append("▸ 检查项 ").append(it.key).append("（").append(it.title).append("）适用法条：\n");
            if (part == null || part.isEmpty()) {
                sb.append("  （本项未检索到本地法条，请勿编造条文号；无法用清单条文支撑时输出 hit=false）\n");
            } else {
                any = true;
                for (RetrievedClause c : part) {
                    sb.append("  【").append(++n).append("】")
                            .append(c.getLawName() == null ? "" : c.getLawName()).append(" ")
                            .append(c.getArticleNo() == null ? "" : c.getArticleNo());
                    String status = validityLabel(c.getValidityStatus());
                    if (status != null) {
                        sb.append("【").append(status).append("】");
                    }
                    sb.append(" [ref:").append(c.getSourceId()).append("]\n");
                    if (c.getContent() != null) {
                        sb.append("    ").append(c.getContent().replace("\n", " ")).append("\n");
                    }
                }
            }
            sb.append("\n");
        }
        if (!any) {
            return "（本次未能检索到可用法条，请勿凭记忆写出任何条文号；所有检查项均输出 hit=false）";
        }
        return sb.toString().trim();
    }

    /**
     * 合规轮覆盖度补判：只对“清单里有、模型没返回”的条目再判一次。
     *
     * <p>与第一轮的 {@code retryMissingRules} 同构，保证第二轮条数也由清单决定，
     * 不受模型单次输出完整性的影响。</p>
     */
    private List<ComplianceChecker.Judgement> retryMissingCompliance(
            List<ComplianceChecker.CheckItem> missing, String groupedLawRef,
            String contractClauses, String positionBlock, int[] tokenAcc) {
        try {
            String prompt = COMPLIANCE_PROMPT_TEMPLATE
                    .replace("__REVIEW_POSITION__", positionBlock)
                    .replace("__CHECK_LIST__", ComplianceChecker.renderCheckList(missing))
                    .replace("__LAW_REF__", groupedLawRef)
                    .replace("__CONTRACT_TEXT__", contractClauses);
            ChatRequest req = ChatRequest.builder()
                    .messages(java.util.List.of(
                            SystemMessage.from("你是合同法合规审查专家，逐条判定并只输出严格 JSON。"),
                            UserMessage.from(prompt)))
                    .build();
            ChatResponse resp = deepSeekModel.doChat(req, CallType.CONTRACT_REVIEW, null);
            accumulate(tokenAcc, resp);
            List<ComplianceChecker.Judgement> extra =
                    ComplianceChecker.parse(resp.aiMessage().text(), missing);
            return extra == null ? java.util.List.of() : extra;
        } catch (Exception e) {
            log.warn("[法条合规轮] 覆盖度补判失败: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 抽取过滤后文本里保留的风险块标题（去等级、归一），用于让结构化风险项与报告正文严格对齐。
     */
    private static Set<String> validBlockTitles(String normalized, String prefix) {
        Set<String> set = new HashSet<>();
        if (normalized == null || normalized.isBlank()) {
            return set;
        }
        String marker = "#### " + prefix + "：";
        for (String line : normalized.split("\n")) {
            String t = line.trim();
            if (t.startsWith(marker)) {
                set.add(normKey(stripLevel(t.substring(marker.length()).trim())));
            }
        }
        return set;
    }

    /** 把法条清单渲染成带 [ref:id] 的文本块；每条自带 ref，模型可逐条对应引用。 */
    private String buildLawRefBlock(List<RetrievedClause> clauses) {
        if (clauses == null || clauses.isEmpty()) {
            return "（本次未能检索到可用法条，请勿凭记忆写出任何条文号）";
        }
        StringBuilder sb = new StringBuilder();
        int i = 1;
        for (RetrievedClause c : clauses) {
            sb.append("【").append(i++).append("】")
                    .append(c.getLawName() == null ? "" : c.getLawName()).append(" ")
                    .append(c.getArticleNo() == null ? "" : c.getArticleNo());
            String status = validityLabel(c.getValidityStatus());
            if (status != null) {
                sb.append("【").append(status).append("】");
            }
            sb.append(" [ref:").append(c.getSourceId()).append("]\n");
            if (c.getContent() != null) {
                sb.append(c.getContent()).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    /** 效力状态代码转中文标签，取不到返回 null，不臆造。 */
    private String validityLabel(String code) {
        if (code == null || code.isBlank()) return null;
        return switch (code) {
            case "current" -> "现行有效";
            case "repealed" -> "已废止";
            case "pending" -> "尚未生效";
            default -> null;
        };
    }

    /**
     * 按风险标题去重：轮内重复、以及两轮之间重复的同一风险只保留一条。
     *
     * @param seenTitles 跨轮共享的已见标题集合（调用方复用同一集合即可实现跨轮去重）
     */
    //endregion

    //region 【G】风险去重、过滤与计数

    /** 按风险标题去重，保留首次出现的风险块，避免两轮审查重复列同一问题。 */
    private String dedupeRiskBlocks(String normalized, String prefix, Set<String> seenTitles) {
        if (normalized == null || normalized.isBlank()) return "";
        String marker = "#### " + prefix + "：";

        StringBuilder preamble = new StringBuilder();
        List<String> blocks = new ArrayList<>();
        StringBuilder cur = null;
        for (String line : normalized.split("\n")) {
            if (line.trim().startsWith(marker)) {
                if (cur != null) blocks.add(cur.toString());
                cur = new StringBuilder(line).append("\n");
            } else Objects.requireNonNullElse(cur, preamble).append(line).append("\n");
        }
        if (cur != null) blocks.add(cur.toString());

        StringBuilder out = new StringBuilder();
        String pre = preamble.toString().trim();
        if (!pre.isEmpty()) out.append(pre).append("\n");

        for (String block : blocks) {
            String firstLine = block.split("\n", 2)[0].trim();
            String title = firstLine.length() > marker.length()
                    ? firstLine.substring(marker.length()).trim() : firstLine;
            String key = normKey(stripLevel(title));
            if (key.isEmpty()) key = normKey(title);
            if (!key.isEmpty() && !seenTitles.add(key)) {
                continue; // 重复风险，丢弃
            }
            out.append(block.trim()).append("\n");
        }
        return out.toString().trim();
    }

    /**
     * 合规轮硬校验：剔除不含 [ref:xxx] 法条依据的风险块。
     *
     * <p>合规轮的唯一判据是本地法条清单——没有 [ref:] 就等于“无法用本地法条支撑”，
     * 一律不对外展示（报告正文、落库、下发三处均不含），从机制上杜绝模型凭记忆编造条文号。</p>
     *
     * @param normalized 已 normalize 的合规轮文本
     * @param prefix     合规风险块前缀
     * @return 仅保留含 [ref:] 的块的文本；无命中时返回空串
     */
    private String filterBlocksWithRef(String normalized, String prefix) {
        if (normalized == null || normalized.isBlank()) return "";
        String marker = "#### " + prefix + "：";

        StringBuilder preamble = new StringBuilder();
        List<String> blocks = new ArrayList<>();
        StringBuilder cur = null;
        for (String line : normalized.split("\n")) {
            if (line.trim().startsWith(marker)) {
                if (cur != null) blocks.add(cur.toString());
                cur = new StringBuilder(line).append("\n");
            } else Objects.requireNonNullElse(cur, preamble).append(line).append("\n");
        }
        if (cur != null) blocks.add(cur.toString());

        StringBuilder out = new StringBuilder();
        String pre = preamble.toString().trim();
        if (!pre.isEmpty()) out.append(pre).append("\n");

        for (String block : blocks) {
            if (block.contains("[ref:")) {
                out.append(block.trim()).append("\n");
            } else {
                log.info("[合同审查] 合规轮剔除无本地法条依据的风险块: {}", block.split("\n", 2)[0].trim());
            }
        }
        return out.toString().trim();
    }

    /** 去掉标题里的风险等级标记（【高风险】/（HIGH）等），只留风险名用于去重比较。 */
    private static String stripLevel(String title) {
        if (title == null) return "";
        return title.replaceAll("[【\\[（(]\\s*([高中低])风险\\s*[】\\]）)]", "")
                .replaceAll("[【\\[（(]\\s*(HIGH|MEDIUM|LOW)\\s*[】\\]）)]", "")
                .trim();
    }

    /** 去重键：去掉空白与常见标点并转小写。 */
    private static String normKey(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s【】\\[\\]（）()，。、：:；;！!？?—\\-]", "").toLowerCase();
    }

    private int countBlocks(String text, String prefix) {
        if (text == null || text.isBlank()) return 0;
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(prefix, idx)) >= 0) {
            count++;
            idx += prefix.length();
        }
        return count;
    }

    /**
     * 提取合同要素并存入 MySQL。
     *
     * <p>tokenAcc 是流水线共享的累加器，这里第三次大模型调用（要素提取）也会往里累加，
     * 保证落库的 token 覆盖三轮调用。</p>
     *
     * @return 落库后的 ContractInfo（含自增 id，供风险项关联）；失败返回 null
     */
    //endregion

    //region 【H】合同信息落库与 token 统计

    /**
     * 从报告与合同文本中提取合同要素（相对方、金额、期限），保存合同台账与风险明细。
     */
    private ContractInfo extractAndSaveContractInfo(String filePath, String contractText, String reportFileName,
                                                    int[] tokenAcc, String playbookVersion,
                                                    ContractReviewProfile profile, CaseInfo caseInfo,
                                                    String tenantId) {
        try {
            String promptTemplate = """
                请从以下合同文本中提取核心商业要素。严格输出纯 JSON，不要输出任何解释或 Markdown 标记。
                字段要求（必须用以下英文字段名作为 key）：
                - partyA：甲方名称（如果没有填"未约定"）
                - partyB：乙方名称（如果没有填"未约定"）
                - contractAmount：合同总金额（纯数字，如果没有则填 0）
                - penaltyRate：违约金比例（如果有，填"万分之五"等文字；没有填"未约定"）
                - jurisdiction：争议管辖约定（如：甲方住所地法院、仲裁委等）
                - effectiveDate：合同生效日期（如：2026-11-27，如果空白填"空白"）
                
                【合同文本】
                __CONTRACT_TEXT__
                """;
            String prompt = promptTemplate.replace("__CONTRACT_TEXT__", contractText);

            ChatRequest request = ChatRequest.builder()
                    .messages(java.util.List.of(SystemMessage.from("你是一个精准的 JSON 数据提取器。"), UserMessage.from(prompt)))
                    .build();

            ChatResponse resp = deepSeekModel.doChat(request, CallType.CONTRACT_REVIEW, null);
            // ★ 要素提取这轮也累加到 tokenAcc
            accumulate(tokenAcc, resp);

            String jsonStr = resp.aiMessage().text().replaceAll("(?s)```(?:json)?\\s*(.*?)\\s*```", "$1").trim();
            JSONObject json = JSON.parseObject(jsonStr);

            ContractInfo info = new ContractInfo();
            info.setTenantId(tenantId);
            info.setFilePath(filePath);
            info.setPartyA(json.getString("partyA"));
            info.setPartyB(json.getString("partyB"));
            info.setContractAmount(json.getBigDecimal("contractAmount"));
            info.setPenaltyRate(json.getString("penaltyRate"));
            info.setJurisdiction(json.getString("jurisdiction"));
            info.setEffectiveDate(json.getString("effectiveDate"));
            info.setReviewTime(java.time.LocalDateTime.now());

            // ★ token 落库（包含三轮调用）
            info.setPromptTokens(tokenAcc[0]);
            info.setCompletionTokens(tokenAcc[1]);
            info.setTotalTokens(tokenAcc[0] + tokenAcc[1]);

            info.setReportFileName(reportFileName);
            info.setPlaybookVersion(playbookVersion);
            info.setOriginalFileName(originalFileName(filePath));
            if (caseInfo != null) {
                info.setCaseId(caseInfo.getId());
                info.setCaseName(caseInfo.getCaseName());
            }
            if (profile != null) {
                info.setReviewProfileId(profile.getId());
                info.setReviewProfileName(profile.getName());
                info.setReviewStance(profile.getStance());
                info.setReviewStrictness(profile.getStrictness());
            } else {
                info.setReviewStance("NEUTRAL");
                info.setReviewStrictness("STANDARD");
            }

            ContractInfo saved = contractInfoRepository.save(info);
            log.info("成功提取并保存合同要素：甲方={}, 金额={}, tokens(in/out/total)={}/{}/{}",
                    saved.getPartyA(), saved.getContractAmount(),
                    saved.getPromptTokens(), saved.getCompletionTokens(), saved.getTotalTokens());
            return saved;
        } catch (Exception e) {
            log.error("提取合同要素失败，不影响主流程", e);
            return null;
        }
    }

    /**
     * agentmcp 存储名为“8位随机前缀_原始文件名”，这里还原原始文件名用于版本归组。
     */
    private static String originalFileName(String filePath) {
        if (filePath == null) {
            return null;
        }
        String name = filePath;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        return name.replaceFirst("^[A-Za-z0-9]{8}_", "");
    }

    /**
     * 结构化风险落库：关联到本次审查记录，供台账回看与前端定位。
     *
     * <p>落库失败只记日志，不影响审查主流程。</p>
     */
    private void saveRiskItems(ContractInfo info, String filePath, List<RiskItem> risks) {
        if (info == null || info.getId() == null || risks == null || risks.isEmpty()) {
            return;
        }
        try {
            riskItemRepository.deleteByContractId(info.getId());
            java.time.LocalDateTime now = java.time.LocalDateTime.now();
            for (RiskItem r : risks) {
                r.setContractId(info.getId());
                r.setTenantId(info.getTenantId());
                r.setFilePath(filePath);
                r.setCreateTime(now);
                // 新检出的风险一律进入待复核，交给律师做采纳/忽略处置
                if (r.getReviewStatus() == null || r.getReviewStatus().isBlank()) {
                    r.setReviewStatus(RiskItem.STATUS_PENDING);
                }
                r.setReviewer(null);
                r.setReviewComment(null);
                r.setReviewTime(null);
            }
            riskItemRepository.saveAll(risks);
            log.info("结构化风险落库完成: contractId={}, count={}", info.getId(), risks.size());
        } catch (Exception e) {
            log.error("结构化风险落库失败，不影响主流程", e);
        }
    }

    /** 从 ChatResponse 里读 token，缺失返回 0 */
    private int[] readUsage(ChatResponse response) {
        try {
            var tu = response.metadata().tokenUsage();
            if (tu == null) return new int[]{0, 0};
            int in = tu.inputTokenCount() != null ? tu.inputTokenCount() : 0;
            int out = tu.outputTokenCount() != null ? tu.outputTokenCount() : 0;
            return new int[]{in, out};
        } catch (Exception e) {
            return new int[]{0, 0};
        }
    }

    /** 累加：把一个 ChatResponse 的 token 塞进累加器 */
    private void accumulate(int[] acc, ChatResponse response) {
        int[] cur = readUsage(response);
        acc[0] += cur[0];
        acc[1] += cur[1];
    }

    /**
     * 流水线结果：一次性把文件名、正文、token、结构化风险四个信息带回来。
     */
    //endregion

    //region 【I】流水线结果模型

    public static class ReviewPipelineResult {
        public final String fileName;
        public final String content;
        public final int promptTokens;
        public final int completionTokens;
        public final List<RiskItem> risks;
        public final Long contractId;
        public final String profileName;

        public ReviewPipelineResult(String fileName, String content, int promptTokens, int completionTokens,
                                    List<RiskItem> risks, Long contractId, String profileName) {
            this.fileName = fileName;
            this.content = content;
            this.promptTokens = promptTokens;
            this.completionTokens = completionTokens;
            this.risks = risks;
            this.contractId = contractId;
            this.profileName = profileName;
        }
    }

    //endregion

}
