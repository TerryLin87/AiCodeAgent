package com.zlh.aiagent.service.law.subagent;

import com.zlh.aiagent.data.common.subagent.SubAgentResult;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.enums.CallType;
import com.zlh.aiagent.instances.IAgentStreamCallback;
import com.zlh.aiagent.instances.IStreamChatCallback;
import com.zlh.aiagent.instances.subagent.ISubAgent;
import com.zlh.aiagent.model.DeepSeekModel;
import com.zlh.aiagent.service.common.SessionManager;
import com.zlh.aiagent.service.law.KnowledgeService;
import com.zlh.aiagent.service.law.LawRetrievalService;
import com.zlh.aiagent.service.common.CitationStore;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 法务咨询子 Agent。
 *
 * <p>适用领域：law。负责法条咨询、法律风险分析、方案建议。</p>
 *
 * <p>职责边界：本子 Agent 不直接接大模型做通用对话，而是先走 {@link LawRetrievalService}
 * 做一次法条检索，把结构化法条作为上下文交给大模型，从而保证回答有据可查、可引用。</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "agent.domain.name", havingValue = "law")
public class LegalConsultationSubAgent implements ISubAgent {

    @Autowired
    private LawRetrievalService lawRetrievalService;

    @Autowired
    private DeepSeekModel deepSeekModel;

    @Autowired
    private CitationStore citationStore;

    @Autowired
    private SessionManager sessionManager;

    @Autowired
    private KnowledgeService knowledgeService;

    /** 读取的历史消息条数上限（约最近 3 轮问答）。 */
    private static final int HISTORY_MAX_MESSAGES = 6;

    /** 自动注入的所内知识片段条数与相似度阈值：只取高相关，避免噪声挤占上下文 */
    private static final int KB_TOP_K = 3;
    private static final double KB_MIN_SCORE = 0.45;

    /** 法条召回条数：口语化提问需要更宽的候选池，避免核心条文被挤掉 */
    private static final int CLAUSE_TOP_K = 8;

    /** 劳资纠纷的规则化补充检索：主召回常只命中实体条款，时效与举证责任需要额外补 */
    private static final List<String> LABOR_KEYWORDS = List.of(
            "劳动", "工资", "加班", "解除", "辞退", "试用期", "社保", "工伤", "竞业", "二倍", "经济补偿", "年休假");
    private static final String LABOR_SUPPLEMENT_QUERY = "劳动争议 仲裁时效 一年 举证责任";
    /** 注入模型的总条数上限（主召回 + 补充） */
    private static final int MAX_CLAUSES = 10;

    /** 单条历史消息截断长度，防止早期长答案把 Prompt 撑爆。 */
    private static final int HISTORY_ITEM_MAX_CHARS = 400;

    @Override
    public String getName() {
        return "legal-consultation";
    }

    @Override
    public String getDomain() {
        return "law";
    }

    @Override
    public String getCapability() {
        return "法律咨询专家：负责法条引用、法律风险预判、方案建议。"
                + "当用户询问具体法律问题（如赔偿标准、诉讼时效、合同效力）时使用。";
    }

    @Override
    public List<String> getRoutingKeywords() {
        return List.of(
                "法律咨询", "法条", "违法", "合法", "赔偿", "责任",
                "起诉", "诉讼", "仲裁", "合同", "纠纷", "风险",
                "能不能", "是否合法", "怎么处理", "如何处理"
        );
    }

    @Override
    public SubAgentResult execute(String task, Map<String, Object> context) {
        long start = System.currentTimeMillis();
        try {
            // 1. 检索法条（阈值 0.3：口语化提问用 0.4 容易一条都召不回）
            //    先把口语化问题改写成检索关键词，再召回；改写失败自动回退原问题
            String searchQuery = expandQuery(task);
            List<RetrievedClause> clauses = lawRetrievalService.searchClauses(searchQuery, CLAUSE_TOP_K, 0.3);
            if (clauses.isEmpty() && !searchQuery.equals(task)) {
                clauses = lawRetrievalService.searchClauses(task, CLAUSE_TOP_K, 0.3);
            }
            clauses = supplementLaborClauses(task, clauses);

            // 2. 注册引用（关键：让外层 extractCitations 能拿到）
            String refTag = citationStore.registerAll(clauses);

            // 2.1 所内知识库：把高相关片段一并作为参考（租户取自请求上下文）
            List<Map<String, Object>> kbHits = searchKnowledge(task);

            // 3. 拼装 Prompt 并同步调用（带本会话历史，支持多轮追问）
            ChatRequest request = buildRequest(task, clauses, kbHits, refTag, sessionIdOf(context));

            ChatResponse response = deepSeekModel.doChat(request);
            String answer = response.aiMessage().text();

            long cost = System.currentTimeMillis() - start;
            return SubAgentResult.success(answer, cost);

        } catch (Exception e) {
            log.error("LegalConsultationSubAgent 执行失败", e);
            return SubAgentResult.failure("法律咨询失败：" + e.getMessage(),
                    System.currentTimeMillis() - start);
        }
    }

    /**
     * 真流式执行：检索法条并登记引用后，直接把模型 token 逐块透传给前端。
     *
     * <p>关键点：检索与登记引用在调用方（SSE 工作线程）内完成，引用缓存能正确落到当前会话；
     * 模型侧由 {@link DeepSeekModel#streamChat} 阻塞驱动，token 回调仅负责转发。</p>
     */
    @Override
    public String executeStream(String task, Map<String, Object> context,
                                IAgentStreamCallback callback) {
        try {
            // 1. 检索法条（阈值 0.3）；口语化问题先改写为检索关键词
            String searchQuery = expandQuery(task);
            List<RetrievedClause> clauses = lawRetrievalService.searchClauses(searchQuery, CLAUSE_TOP_K, 0.3);
            if (clauses.isEmpty() && !searchQuery.equals(task)) {
                clauses = lawRetrievalService.searchClauses(task, CLAUSE_TOP_K, 0.3);
            }
            clauses = supplementLaborClauses(task, clauses);

            // 2. 注册引用（在 SSE 线程内执行，sessionId 正确）
            String refTag = citationStore.registerAll(clauses);

            // 2.1 所内知识库：高相关片段作为参考（SSE 线程已恢复租户上下文）
            List<Map<String, Object>> kbHits = searchKnowledge(task);

            // 3. 拼装 Prompt（带本会话历史，支持多轮追问）
            ChatRequest request = buildRequest(task, clauses, kbHits, refTag, sessionIdOf(context));

            // 4. 逐 token 透传（剥离 [ref:...] 标记，跨分片的未闭合 '[ref' 暂缓发送）
            StringBuilder full = new StringBuilder();
            StringBuilder buf = new StringBuilder();
            AtomicReference<Throwable> errRef = new AtomicReference<>();
            deepSeekModel.streamChat(request, CallType.MAIN_CHAT, new IStreamChatCallback() {
                @Override
                public void onToken(String token) {
                    full.append(token);   // 原文保留 [ref:...]，供外层回查引用
                    buf.append(token);

                    int lastOpen = buf.lastIndexOf("[");
                    int lastClose = buf.lastIndexOf("]");
                    if (lastOpen > lastClose) {
                        // 存在未闭合的 '[ref:'，暂缓发送，等后续分片拼完整
                        String toSend = buf.substring(0, lastOpen);
                        if (!toSend.isEmpty()) callback.onToken(toSend);
                        buf.delete(0, lastOpen);
                    } else {
                        String toSend = buf.toString().replaceAll("\\[ref:[^\\]]*\\]", "");
                        if (!toSend.isEmpty()) callback.onToken(toSend);
                        buf.setLength(0);
                    }
                }

                @Override
                public void onCompleteToolCalls(List<ToolExecutionRequest> toolExecutionRequests) {
                    // 咨询场景不启用工具调用，忽略
                }

                @Override
                public void onComplete() {
                    // 收尾 flush：把缓冲里剩余内容（去掉 ref 标记）补发，避免丢字
                    if (buf.length() > 0) {
                        String rest = buf.toString().replaceAll("\\[ref:[^\\]]*\\]", "");
                        if (!rest.isEmpty()) callback.onToken(rest);
                        buf.setLength(0);
                    }
                }

                @Override
                public void onError(Throwable throwable) {
                    errRef.set(throwable);
                }
            });

            if (errRef.get() != null) {
                throw new RuntimeException(errRef.get());
            }
            return full.toString();

        } catch (Exception e) {
            log.error("LegalConsultationSubAgent 流式执行失败", e);
            throw new RuntimeException("法律咨询流式执行失败：" + e.getMessage(), e);
        }
    }

    /** 拼装法务咨询请求：系统提示 + 检索到的法条 + 所内知识 + 历史对话 + 用户问题 + 引用标记 */
    private ChatRequest buildRequest(String task, List<RetrievedClause> clauses,
                                     List<Map<String, Object>> kbHits, String refTag, String sessionId) {
        String systemPrompt = """
                你是一个专业的法务咨询助手。
                请严格依据【检索到的法条】回答用户问题，禁止使用自身常识编造法条。
                如果检索结果为空或与问题无关，请直接回答“未检索到相关法条，建议人工核查”。
                回答中必须引用具体法律名称和条号，并原样保留 [ref:xxx] 标签。
                若【律所内部知识】与本问题相关，应优先遵循律所内部制度与办案规范，并注明来源标题（如：根据《合同用印与归档管理办法》）。
                涉及劳动争议时，如材料包含仲裁时效或举证责任规定，应提示申请仲裁的时效期间与举证注意事项。
                """;

        StringBuilder userPrompt = new StringBuilder("【检索到的法条】\n");
        if (clauses.isEmpty()) {
            userPrompt.append("（无）\n");
        } else {
            for (RetrievedClause c : clauses) {
                userPrompt.append("- ").append(c.getLawName()).append(" ")
                        .append(c.getArticleNo() == null ? "" : c.getArticleNo())
                        .append("：").append(c.getContent()).append("\n");
            }
        }

        if (kbHits != null && !kbHits.isEmpty()) {
            userPrompt.append("\n【律所内部知识】\n");
            for (Map<String, Object> item : kbHits) {
                userPrompt.append("- 来源：").append(item.get("title"))
                        .append("：").append(oneLine(String.valueOf(item.get("snippet")))).append("\n");
            }
        }
        // 历史对话：用于理解“那这种情形呢”之类的追问，避免每轮都从零开始
        String history = historyBlock(sessionId);
        if (!history.isEmpty()) {
            userPrompt.append("\n【历史对话（仅用于理解追问，不要重复回答）】\n").append(history);
        }

        userPrompt.append("\n【用户问题】\n").append(task);
        userPrompt.append("\n\n").append(refTag);

        return ChatRequest.builder()
                .messages(List.of(
                        SystemMessage.from(systemPrompt),
                        UserMessage.from(userPrompt.toString())
                ))
                .build();
    }


    /**
     * 把口语化问题改写成法条检索关键词（如“公司没签合同能主张双倍工资吗”
     * → “未订立书面劳动合同 二倍工资”），提升核心条文的召回率。
     * 任何异常都回退原问题，不影响主流程。
     */
    private String expandQuery(String task) {
        if (task == null || task.isBlank()) {
            return task;
        }
        try {
            String prompt = "把下面的法律咨询问题改写成用于法条检索的关键词：保留核心法律概念与诉求"
                    + "（如：未订立书面劳动合同、二倍工资、仲裁时效），只输出一行关键词，不要解释。\n问题：" + task;
            ChatResponse resp = deepSeekModel.doChat(ChatRequest.builder()
                    .messages(List.of(UserMessage.from(prompt)))
                    .build(), CallType.ROUTING, null);
            String text = resp == null || resp.aiMessage() == null ? null : resp.aiMessage().text();
            if (text == null || text.isBlank()) {
                return task;
            }
            String cleaned = text.replaceAll("\\s+", " ").trim();
            return cleaned.length() > 80 ? task : cleaned;
        } catch (Exception e) {
            log.warn("检索词改写失败，使用原问题: {}", e.getMessage());
            return task;
        }
    }

    /**
     * 劳资纠纷规则化补充检索：追加仲裁时效与举证责任条款（按法名+条号去重、总量封顶）。
     * 主召回按问题语义排序，时效/举证这类“背景规则”经常排在后面被截掉。
     */
    private List<RetrievedClause> supplementLaborClauses(String task, List<RetrievedClause> clauses) {
        if (task == null || task.isBlank()) {
            return clauses;
        }
        String lower = task.toLowerCase();
        if (LABOR_KEYWORDS.stream().noneMatch(lower::contains)) {
            return clauses;
        }
        try {
            List<RetrievedClause> extra = lawRetrievalService.searchClauses(LABOR_SUPPLEMENT_QUERY, 4, 0.3);
            if (extra == null || extra.isEmpty()) {
                return clauses;
            }
            Set<String> seen = new HashSet<>();
            for (RetrievedClause c : clauses) {
                seen.add(clauseKey(c));
            }
            List<RetrievedClause> merged = new ArrayList<>(clauses);
            for (RetrievedClause c : extra) {
                if (c != null && seen.add(clauseKey(c))) {
                    merged.add(c);
                }
            }
            return merged.size() > MAX_CLAUSES ? new ArrayList<>(merged.subList(0, MAX_CLAUSES)) : merged;
        } catch (Exception e) {
            log.warn("劳资补充检索失败，忽略: {}", e.getMessage());
            return clauses;
        }
    }

    private static String clauseKey(RetrievedClause c) {
        return (c.getLawName() == null ? "" : c.getLawName()) + "|"
                + (c.getArticleNo() == null ? "" : c.getArticleNo());
    }

    /** 检索所内知识；知识库未配置或检索失败时返回空列表，不影响咨询主流程。 */
    private List<Map<String, Object>> searchKnowledge(String task) {
        if (knowledgeService == null || task == null || task.isBlank()) {
            return List.of();
        }
        try {
            Map<String, Object> result = knowledgeService.search(task, KB_TOP_K, KB_MIN_SCORE);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) result.get("list");
            return items == null ? List.of() : items;
        } catch (Exception e) {
            log.warn("所内知识检索失败，忽略: {}", e.getMessage());
            return List.of();
        }
    }

    private static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    /**
     * 本会话最近的问答历史，拼成“用户/助手”文本块；无会话或无历史返回空串。
     *
     * <p>多轮记忆的来源是 {@link SessionManager} 的会话 ChatMemory——主流式/同步链路
     * 在每轮结束后已把问答写入会话，这里只负责读回来注入 Prompt，不做二次落库。</p>
     */
    private String historyBlock(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || sessionManager == null) {
            return "";
        }
        List<ChatMessage> recent = sessionManager.getRecentMessages(sessionId, HISTORY_MAX_MESSAGES);
        if (recent == null || recent.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ChatMessage msg : recent) {
            String role;
            String text;
            if (msg instanceof UserMessage um) {
                role = "用户";
                text = um.singleText();
            } else if (msg instanceof AiMessage am) {
                role = "助手";
                text = am.text();
            } else {
                // 工具调用/工具结果不进入咨询上下文
                continue;
            }
            if (text == null || text.isBlank()) {
                continue;
            }
            if (text.length() > HISTORY_ITEM_MAX_CHARS) {
                text = text.substring(0, HISTORY_ITEM_MAX_CHARS) + "…";
            }
            sb.append(role).append("：").append(text).append("\n");
        }
        return sb.toString();
    }

    /** 从上下文取 sessionId（由主链路透传；缺失时退化为无记忆，不影响单轮问答）。 */
    private static String sessionIdOf(Map<String, Object> context) {
        if (context == null) {
            return null;
        }
        Object v = context.get("sessionId");
        return v == null ? null : v.toString();
    }

    @Override
    public List<String> getExcludeKeywords() {
        return Arrays.asList("审查", "合同审查", "风险", "报告", "审核", "类案", "对比", "修改");
    }
}