package com.zlh.aiagent;

import com.zlh.aiagent.data.common.InMemorySessionStore;
import com.zlh.aiagent.data.common.subagent.SubAgentResult;
import com.zlh.aiagent.model.DeepSeekModel;
import com.zlh.aiagent.service.common.SessionManager;
import com.zlh.aiagent.service.law.LawRetrievalService;
import com.zlh.aiagent.service.law.subagent.LegalConsultationSubAgent;
import com.zlh.aiagent.tools.AgentTools;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 法务咨询多轮记忆测试：
 * 同一会话的第二轮提问，Prompt 中必须带上第一轮的问答；
 * 无 sessionId（如调试直调）时退化为单轮，不得报错。
 */
@ExtendWith(MockitoExtension.class)
class LegalConsultationMemoryTest {

    @Mock
    private LawRetrievalService lawRetrievalService;

    @Mock
    private AgentTools agentTools;

    @Mock
    private DeepSeekModel deepSeekModel;

    private SessionManager sessionManager;

    private LegalConsultationSubAgent subAgent;

    @BeforeEach
    void setUp() {
        sessionManager = new SessionManager(new InMemorySessionStore());
        subAgent = new LegalConsultationSubAgent();
        ReflectionTestUtils.setField(subAgent, "lawRetrievalService", lawRetrievalService);
        ReflectionTestUtils.setField(subAgent, "agentTools", agentTools);
        ReflectionTestUtils.setField(subAgent, "sessionManager", sessionManager);
        ReflectionTestUtils.setField(subAgent, "deepSeekModel", deepSeekModel);
    }

    @Test
    void 第二轮咨询_Prompt包含历史问答() {
        when(lawRetrievalService.searchClauses(anyString(), anyInt(), any())).thenReturn(List.of());
        when(agentTools.registerCitations(anyList())).thenReturn("");
        when(deepSeekModel.doChat(any(ChatRequest.class)))
                .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("第二轮回答")).build());

        String sid = "s-memory";
        sessionManager.getOrCreateSession(sid);
        sessionManager.addUserMessage(sid, "公司没签劳动合同，能主张双倍工资吗？");
        sessionManager.addAssistantMessage(sid, "可以，依据劳动合同法第八十二条主张二倍工资。");

        Map<String, Object> ctx = new HashMap<>();
        ctx.put("sessionId", sid);
        SubAgentResult result = subAgent.execute("那如果只签了试用期合同呢？", ctx);
        assertTrue(result.isSuccess());

        String prompt = capturedUserText();
        assertTrue(prompt.contains("【历史对话"), "第二轮 Prompt 应包含历史对话块");
        assertTrue(prompt.contains("公司没签劳动合同"), "历史中应包含上一轮用户问题");
        assertTrue(prompt.contains("劳动合同法第八十二条"), "历史中应包含上一轮助手回答");
        assertTrue(prompt.contains("那如果只签了试用期合同呢？"), "本轮问题仍需出现在 Prompt 中");
    }

    @Test
    void 无sessionId_退化为单轮不报错() {
        when(lawRetrievalService.searchClauses(anyString(), anyInt(), any())).thenReturn(List.of());
        when(agentTools.registerCitations(anyList())).thenReturn("");
        when(deepSeekModel.doChat(any(ChatRequest.class)))
                .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("回答")).build());

        SubAgentResult result = subAgent.execute("劳动仲裁时效是多久？", null);
        assertTrue(result.isSuccess());

        String prompt = capturedUserText();
        assertFalse(prompt.contains("【历史对话"), "无会话时不应拼接历史块");
        assertTrue(prompt.contains("劳动仲裁时效是多久？"));
    }

    /** 抓取最近一次 doChat 请求中的用户消息文本。 */
    private String capturedUserText() {
        ArgumentCaptor<ChatRequest> captor = ArgumentCaptor.forClass(ChatRequest.class);
        verify(deepSeekModel).doChat(captor.capture());
        UserMessage userMessage = (UserMessage) captor.getValue().messages().get(1);
        return userMessage.singleText();
    }
}
