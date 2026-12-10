package com.zlh.aiagent;

import com.zlh.aiagent.data.common.subagent.SubAgentResult;
import com.zlh.aiagent.enums.CallType;
import com.zlh.aiagent.instances.subagent.ISubAgent;
import com.zlh.aiagent.model.DeepSeekModel;
import com.zlh.aiagent.service.common.SubAgentRoutingService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.output.FinishReason;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("子 Agent 路由测试")
class SubAgentRoutingServiceTest {

    @Mock
    private DeepSeekModel chatModel;

    private SubAgentRoutingService routingService;

    private static class FakeAgent implements ISubAgent {
        private final String name;
        private final List<String> keywords;
        FakeAgent(String name) { this(name, List.of()); }
        FakeAgent(String name, List<String> keywords) { this.name = name; this.keywords = keywords; }
        @Override public SubAgentResult execute(String task, Map<String, Object> ctx) {
            return SubAgentResult.success("executed: " + task, 10);
        }
        @Override public String getName() { return name; }
        @Override public String getCapability() { return name + " capability"; }
        @Override public List<String> getRoutingKeywords() { return keywords; }
    }

    @BeforeEach
    void setUp() {
        List<ISubAgent> agents = List.of(
                new FakeAgent("explore", List.of("搜索", "查找")),
                new FakeAgent("verify", List.of("验证", "检查")),
                new FakeAgent("plan", List.of("规划", "方案"))
        );
        routingService = new SubAgentRoutingService();
        inject(routingService, "chatModel", chatModel);
        inject(routingService, "allAgents", agents);
        routingService.init();
    }

    private void inject(Object target, String field, Object value) {
        try {
            var f = target.getClass().getDeclaredField(field);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private ChatResponse resp(String content) {
        return ChatResponse.builder()
                .aiMessage(AiMessage.from(content))
                .metadata(ChatResponseMetadata.builder()
                        .modelName("mock")
                        .finishReason(FinishReason.STOP)
                        .build())
                .build();
    }

    @Nested
    @DisplayName("第一级：LLM 路由")
    class LlmRoutingTest {

        @Test
        @DisplayName("合法 JSON 应正确路由到 verify")
        void validJsonRoutesVerify() {
            when(chatModel.doChat(any(ChatRequest.class), eq(CallType.ROUTING), nullable(String.class)))
                    .thenReturn(resp("{\"agent\":\"verify\",\"task\":\"检查代码\",\"reason\":\"验证类\"}"));
            var d = routingService.route("帮我检查代码质量");
            assertEquals("verify", d.agentName());
            assertTrue(d.byLlm());
        }

        @Test
        @DisplayName("LLM 路由到不存在的 Agent 应降级")
        void unknownAgentShouldFallback() {
            when(chatModel.doChat(any(ChatRequest.class), eq(CallType.ROUTING), nullable(String.class)))
                    .thenReturn(resp("{\"agent\":\"unknown\",\"task\":\"x\",\"reason\":\"y\"}"));
            var d = routingService.route("处理一下");
            assertNotEquals("unknown", d.agentName());
        }
    }

    @Nested
    @DisplayName("第二级：关键词兜底")
    class KeywordFallbackTest {

        @Test
        @DisplayName("LLM 返回非法 JSON 时降级关键词")
        void invalidJsonFallback() {
            when(chatModel.doChat(any(ChatRequest.class), eq(CallType.ROUTING), nullable(String.class)))
                    .thenReturn(resp("这不是 JSON"));
            var d = routingService.route("验证一下这段代码");
            assertEquals("verify", d.agentName());
            assertFalse(d.byLlm());
        }

        @Test
        @DisplayName("规划关键词命中 plan")
        void planKeyword() {
            lenient().when(chatModel.doChat(any(ChatRequest.class), eq(CallType.ROUTING), nullable(String.class)))
                    .thenThrow(new RuntimeException("down"));
            var d = routingService.route("帮我制定重构方案");
            assertEquals("plan", d.agentName());
        }

        @Test
        @DisplayName("未知任务兜底 explore")
        void unknownFallbackExplore() {
            lenient().when(chatModel.doChat(any(ChatRequest.class), eq(CallType.ROUTING), nullable(String.class)))
                    .thenThrow(new RuntimeException("down"));
            var d = routingService.route("随便看看");
            assertEquals("explore", d.agentName());
        }

        @Test
        @DisplayName("强信号路由：命中返回具体 Agent，未命中返回 null（不走默认兜底）")
        void strongKeywordRouting() {
            var hit = routingService.routeByStrongKeyword("帮我搜索订单相关代码");
            assertNotNull(hit);
            assertEquals("explore", hit.agentName());

            assertNull(routingService.routeByStrongKeyword("今天天气怎么样"));
            assertNull(routingService.routeByStrongKeyword(null));
        }
    }

    @Nested
    @DisplayName("边界情况")
    class EdgeCaseTest {

        @Test
        @DisplayName("空任务应兜底 explore")
        void emptyTask() {
            var d = routingService.route("");
            assertEquals("explore", d.agentName());
        }

        @Test
        @DisplayName("null 任务应兜底 explore")
        void nullTask() {
            var d = routingService.route(null);
            assertEquals("explore", d.agentName());
        }
    }
}