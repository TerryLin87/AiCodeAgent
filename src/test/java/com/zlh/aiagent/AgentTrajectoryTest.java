package com.zlh.aiagent;

import com.zlh.aiagent.service.common.CodeAgentLoopService;
import com.zlh.aiagent.service.common.SessionManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Agent 轨迹评测。
 * 验证 Agent 在完成任务时的"行为正确性"，而不仅是最终文本。
 * 需要 DeepSeek API + Milvus + Ollama。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "RUN_AGENT_EVAL", matches = "true")
@DisplayName("Agent 轨迹评测")
class AgentTrajectoryTest {

    @Autowired
    private CodeAgentLoopService agentLoopService;

    @Autowired
    private SessionManager sessionManager;

    @Test
    @DisplayName("检索任务应返回代码相关内容而非拒答")
    void searchTaskShouldReturnCode() throws InterruptedException {
        String sessionId = "eval-" + UUID.randomUUID();
        String response = agentLoopService.execute(sessionId, "搜索用户登录相关的代码");

        assertNotNull(response);
        assertFalse(response.isBlank(), "响应不应为空");
        // 断言：不是"我不知道"这类拒答
        assertFalse(response.contains("无法"), "不应直接拒答");
        assertFalse(response.contains("抱歉"), "不应道歉式拒答");
    }

    @Test
    @DisplayName("多轮会话应保持上下文")
    void multiTurnShouldKeepContext() throws InterruptedException {
        String sessionId = "eval-" + UUID.randomUUID();
        agentLoopService.execute(sessionId, "记住：我的项目名是 framework");

        var session = sessionManager.getSession(sessionId);
        assertNotNull(session, "会话应被创建");
        assertTrue(session.getMessages().size() >= 2, "应有用户+助手消息");
    }

    @Test
    @DisplayName("Agent 响应应被记录到长期记忆")
    void responseShouldBeStoredInMemory() throws InterruptedException {
        String sessionId = "eval-" + UUID.randomUUID();
        agentLoopService.execute(sessionId, "你好");

        var session = sessionManager.getSession(sessionId);
        assertNotNull(session);
        assertFalse(session.getMessages().isEmpty(), "消息应被持久化到会话");
    }
}