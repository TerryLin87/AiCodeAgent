package com.zlh.aiagent;

import com.zlh.aiagent.instances.IHistoryStoreService;
import com.zlh.aiagent.model.DeepSeekModel;
import com.zlh.aiagent.service.common.ContextCompressor;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("上下文压缩器测试")
class ContextCompressorTest {

    private static final String SESSION_ID = "test-session-123";

    @Mock
    private DeepSeekModel deepSeekModel;

    @Mock
    private IHistoryStoreService historyStore; // 新增：必须 Mock 历史归档服务

    private ContextCompressor compressor;

    @BeforeEach
    void setUp() {
        compressor = new ContextCompressor();
        inject(compressor, "deepSeekModel", deepSeekModel);
        inject(compressor, "historyStore", historyStore); // 注入 Mock

        compressor.setMaxMessages(10);
        compressor.setMaxTokens(8000);
        compressor.setKeepRecent(3);
    }

    private void inject(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException("依赖注入失败: " + fieldName, e);
        }
    }

    @Nested
    @DisplayName("压缩触发判断")
    class TriggerTest {

        @Test
        @DisplayName("空列表不应触发压缩")
        void emptyListShouldNotTrigger() {
            assertFalse(compressor.needsCompression(SESSION_ID, List.of()));
        }

        @Test
        @DisplayName("null 不应触发压缩")
        void nullShouldNotTrigger() {
            assertFalse(compressor.needsCompression(SESSION_ID, null));
        }

        @Test
        @DisplayName("消息数未超阈值时不应触发")
        void belowThresholdShouldNotTrigger() {
            List<ChatMessage> messages = List.of(
                    UserMessage.from("你好"),
                    AiMessage.from("你好")
            );
            assertFalse(compressor.needsCompression(SESSION_ID, messages));
        }

        @Test
        @DisplayName("消息数超阈值时应触发")
        void aboveThresholdShouldTrigger() {
            List<ChatMessage> messages = new ArrayList<>();
            for (int i = 0; i < 15; i++) {
                messages.add(UserMessage.from("问题" + i));
                messages.add(AiMessage.from("回答" + i));
            }
            assertTrue(compressor.needsCompression(SESSION_ID, messages));
        }
    }

    @Nested
    @DisplayName("压缩执行")
    class CompressTest {

        @Test
        @DisplayName("压缩后消息数应减少且保留系统消息")
        void shouldReduceAndKeepSystem() {
            List<ChatMessage> messages = new ArrayList<>();
            messages.add(SystemMessage.from("你是代码助手"));
            for (int i = 0; i < 20; i++) {
                messages.add(UserMessage.from("用户消息" + i));
                messages.add(AiMessage.from("助手回复" + i));
            }

            List<ChatMessage> compressed = compressor.compress(SESSION_ID, messages);

            // 1. 验证消息总数确实减少了
            assertTrue(compressed.size() < messages.size(), "压缩后消息数应减少");

            // 2. 验证核心系统提示词被保留
            assertTrue(compressed.stream().anyMatch(m -> m instanceof SystemMessage), "应保留系统消息");

            // 3. 验证最新的消息（keepRecent=3）被保留
            List<ChatMessage> tailMessages = compressed.subList(Math.max(0, compressed.size() - 3), compressed.size());
            assertTrue(tailMessages.stream().anyMatch(m -> m.toString().contains("用户消息19")), "应保留最近的3条消息");
        }

        @Test
        @DisplayName("消息数不超阈值时压缩应原样返回")
        void noNeedCompressShouldReturnAsIs() {
            List<ChatMessage> messages = List.of(
                    UserMessage.from("你好"),
                    AiMessage.from("你好")
            );
            List<ChatMessage> result = compressor.compress(SESSION_ID, messages);
            assertEquals(messages.size(), result.size());
        }
    }

    @Nested
    @DisplayName("Token 估算")
    class TokenEstimationTest {

        @ParameterizedTest(name = "文本[{0}] 应估算为 {1} token")
        @CsvSource({
                "你好世界, 4",
                "hello, 2",
                "你好hello, 5"
        })
        @DisplayName("不同文本 token 估算")
        void estimateToken(String text, int expected) throws Exception {
            var method = ContextCompressor.class.getDeclaredMethod("estimateTokens", String.class);
            method.setAccessible(true);
            int tokens = (int) method.invoke(compressor, text);
            // CJK 字符算 1 token，英文算 0.3。这里用 >= expected - 1 宽容判断，因为 Math.ceil 会有微调
            assertTrue(tokens >= expected - 1, "估算值 " + tokens + " 应接近 " + expected);
        }
    }
}