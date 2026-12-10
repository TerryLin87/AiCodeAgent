package com.zlh.aiagent;

import com.zlh.aiagent.service.code.subagent.ExploreSubAgent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ExploreSubAgentTest {
    private final ExploreSubAgent agent = new ExploreSubAgent();

    @ParameterizedTest
    @CsvSource({
            "搜索 UserService, UserService",
            "帮我查找一下 OrderService, OrderService",
            "看看代码生成器, 代码生成器",   // 关键：不能把"代码"误剥
    })
    @DisplayName("extraQuery 只剥前导意图词")
    void extraQuery(String input, String expected) throws Exception {
        var m = ExploreSubAgent.class.getDeclaredMethod("extraQuery", String.class);
        m.setAccessible(true);
        assertEquals(expected, m.invoke(agent, input));
    }

    @Test
    @DisplayName("extractClassAndMethod 支持 类名.方法 / 类名#方法 / 'X 的 y 方法'")
    void extractClassAndMethod() throws Exception {
        var m = ExploreSubAgent.class.getDeclaredMethod("extractClassAndMethod", String.class);
        m.setAccessible(true);
        assertArrayEquals(new String[]{"UserService", "login"},
                (String[]) m.invoke(agent, "UserService.login 的调用"));
        assertArrayEquals(new String[]{"UserService", "login"},
                (String[]) m.invoke(agent, "UserService#login 谁调用"));
        assertArrayEquals(new String[]{"UserService", "login"},
                (String[]) m.invoke(agent, "UserService 的 login 方法"));
    }

    @Test
    @DisplayName("parseTaskIntent: context 为 null 不应 NPE")
    void nullContextShouldNotThrow() throws Exception {
        var m = ExploreSubAgent.class.getDeclaredMethod("parseTaskIntent", String.class, Map.class);
        m.setAccessible(true);
        assertDoesNotThrow(() -> m.invoke(agent, "读取 a.java", null));
    }
}
