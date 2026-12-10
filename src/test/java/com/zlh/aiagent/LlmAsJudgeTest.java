package com.zlh.aiagent;

import com.zlh.aiagent.data.common.EvaluationResult;
import com.zlh.aiagent.service.code.SelfEvaluationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;

/**
 * LLM-as-judge 内容评测。
 * 用 SelfEvaluationService 对固定输入打分，断言不低于基准。
 * 用于检测"改 Prompt 后 Agent 是否变笨"。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "RUN_AGENT_EVAL", matches = "true")
@DisplayName("LLM-as-judge 内容评测")
class LlmAsJudgeTest {

    @Autowired
    private SelfEvaluationService evaluationService;

    @Test
    @DisplayName("高质量代码片段应通过评估（≥7分）")
    void goodCodeShouldPass() {
        String code = """
                public class UserService {
                    private final UserRepository repo;
                    public UserService(UserRepository repo) { this.repo = repo; }
                    public User findById(Long id) {
                        return repo.findById(id).orElseThrow(
                            () -> new UserNotFoundException(id));
                    }
                }
                """;
        EvaluationResult result = evaluationService.evaluate(code, "实现用户查询服务");
        assertTrue(result.getOverallScore() >= 7.0,
                "高质量代码应 ≥7 分，实际: " + result.getOverallScore());
    }

    @Test
    @DisplayName("低质量代码片段应不通过")
    void badCodeShouldFail() {
        String code = "public class A { void f() { int x = 1/0; } }";
        EvaluationResult result = evaluationService.evaluate(code, "实现一个健壮的除法");
        assertFalse(result.isPassed(), "有明显问题的代码不应通过");
    }
}