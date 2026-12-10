package com.zlh.aiagent;

import com.zlh.aiagent.tools.ToolCallGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("工具调用守卫测试")
public class ToolCallGuardTest {
    private ToolCallGuard guard;

    @BeforeEach
    void setUp() {
        guard = new ToolCallGuard();
        // 用反射注入配置（或用 @SpringBootTest + @TestPropertySource）
        inject(guard, "defaultMaxCalls", 3);
        inject(guard, "perToolLimits", Map.of("readFile", 2, "searchCode", 5));
    }

    @Test
    @DisplayName("默认限额：第 3 次允许，第 4 次拒绝")
    void defaultLimit() {
        String sid = "s1";
        assertTrue(guard.tryAcquire(sid, "otherTool"));
        assertTrue(guard.tryAcquire(sid, "otherTool"));
        assertTrue(guard.tryAcquire(sid, "otherTool"));   // 第 3 次仍允许
        assertFalse(guard.tryAcquire(sid, "otherTool"));  // 第 4 次拒绝
    }

    @Test
    @DisplayName("按工具覆盖限额：readFile 只允许 2 次")
    void perToolLimit() {
        String sid = "s2";
        assertTrue(guard.tryAcquire(sid, "readFile"));
        assertTrue(guard.tryAcquire(sid, "readFile"));
        assertFalse(guard.tryAcquire(sid, "readFile"));
        // 其它工具不受影响
        assertTrue(guard.tryAcquire(sid, "searchCode"));
    }

    @Test
    @DisplayName("sessionId 为 null 时一律放行")
    void nullSessionAlwaysAllow() {
        for (int i = 0; i < 100; i++) {
            assertTrue(guard.tryAcquire(null, "any"));
        }
    }

    @Test
    @DisplayName("reset 后计数清零")
    void resetClears() {
        guard.tryAcquire("s3", "t");
        guard.tryAcquire("s3", "t");
        guard.reset("s3");
        assertTrue(guard.tryAcquire("s3", "t"));
        assertEquals(1, guard.currentCount("s3", "t"));
    }

    @Test
    @DisplayName("并发下计数不超限（防 getAndUpdate 竞态）")
    void concurrentNoOverLimit() throws Exception {
        String sid = "s4";
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try { start.await(); } catch (InterruptedException ignored) {}
                if (guard.tryAcquire(sid, "t")) allowed.incrementAndGet();
            });
        }
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

        // 限额 3，最多只允许 3 次（当前实现可能允许 4，这个断言会暴露 bug）
        assertTrue(allowed.get() <= 3, "超过限额！allowed=" + allowed.get());
    }

    private void inject(Object target, String field, Object value) {
        try {
            var f = target.getClass().getDeclaredField(field);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) { throw new RuntimeException(e); }
    }
}
