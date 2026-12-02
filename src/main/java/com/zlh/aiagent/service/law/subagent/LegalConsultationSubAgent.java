package com.zlh.aiagent.service.law.subagent;

import com.zlh.aiagent.data.common.subagent.SubAgentResult;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.enums.CallType;
import com.zlh.aiagent.instances.IAgentStreamCallback;
import com.zlh.aiagent.instances.IStreamChatCallback;
import com.zlh.aiagent.instances.subagent.ISubAgent;
import com.zlh.aiagent.model.DeepSeekModel;
import com.zlh.aiagent.service.law.LawRetrievalService;
import com.zlh.aiagent.tools.AgentTools;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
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
    private AgentTools agentTools;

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
            List<RetrievedClause> clauses = lawRetrievalService.searchClauses(task, 5, 0.3);

            // 2. 注册引用（关键：让外层 extractCitations 能拿到）
            String refTag = agentTools.registerCitations(clauses);

            // 3. 拼装 Prompt 并同步调用
            ChatRequest request = buildRequest(task, clauses, refTag);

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
            // 1. 检索法条（阈值 0.3）
            List<RetrievedClause> clauses = lawRetrievalService.searchClauses(task, 5, 0.3);

            // 2. 注册引用（在 SSE 线程内执行，sessionId 正确）
            String refTag = agentTools.registerCitations(clauses);

            // 3. 拼装 Prompt
            ChatRequest request = buildRequest(task, clauses, refTag);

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

    /** 拼装法务咨询请求：系统提示 + 检索到的法条 + 用户问题 + 引用标记 */
    private ChatRequest buildRequest(String task, List<RetrievedClause> clauses, String refTag) {
        String systemPrompt = """
                你是一个专业的法务咨询助手。
                请严格依据【检索到的法条】回答用户问题，禁止使用自身常识编造法条。
                如果检索结果为空或与问题无关，请直接回答“未检索到相关法条，建议人工核查”。
                回答中必须引用具体法律名称和条号，并原样保留 [ref:xxx] 标签。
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
        userPrompt.append("\n【用户问题】\n").append(task);
        userPrompt.append("\n\n").append(refTag);

        return ChatRequest.builder()
                .messages(List.of(
                        SystemMessage.from(systemPrompt),
                        UserMessage.from(userPrompt.toString())
                ))
                .build();
    }


    @Override
    public List<String> getExcludeKeywords() {
        return Arrays.asList("审查", "合同审查", "风险", "报告", "审核", "类案", "对比", "修改");
    }
}