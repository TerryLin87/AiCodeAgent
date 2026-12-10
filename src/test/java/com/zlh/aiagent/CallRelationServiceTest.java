package com.zlh.aiagent;

import com.zlh.aiagent.data.code.CallRelation;
import com.zlh.aiagent.service.code.CallRelationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("调用关系服务测试")
class CallRelationServiceTest {

    private CallRelationService service;

    @BeforeEach
    void setUp() {
        service = new CallRelationService();
    }

    private CallRelation rel(String callerClass, String callerMethod,
                             String calleeClass, String calleeMethod) {
        return CallRelation.builder()
                .callerProject("proj")
                .callerPackage("com.example")
                .callerClass(callerClass)
                .callerMethod(callerMethod)
                .callerLine(10)
                .calleeProject("proj")
                .calleePackage("com.example")
                .calleeClass(calleeClass)
                .calleeMethod(calleeMethod)
                .callType("method_call")
                .filePath("src/Main.java")
                .build();
    }

    @Nested
    @DisplayName("关系查询")
    class QueryTest {

        @Test
        @DisplayName("添加关系后 findCallers 应返回正确结果")
        void findCallersAfterAdd() {
            service.addRelations(List.of(
                    rel("Controller", "handle", "Service", "process"),
                    rel("AnotherController", "doIt", "Service", "process")
            ));
            assertEquals(2, service.findCallers("Service", "process").size());
        }

        @Test
        @DisplayName("空列表添加不应抛异常")
        void emptyAddShouldNotThrow() {
            assertDoesNotThrow(() -> service.addRelations(List.of()));
            assertDoesNotThrow(() -> service.addRelations(null));
        }

        @Test
        @DisplayName("无匹配时返回空列表")
        void noMatchReturnsEmpty() {
            service.addRelations(List.of(rel("A", "a", "B", "b")));
            assertTrue(service.findCallers("NoSuch", "noMethod").isEmpty());
        }
    }

    @Nested
    @DisplayName("影响分析")
    class ImpactTest {

        @Test
        @DisplayName("应递归追踪调用链")
        void recursiveImpact() {
            service.addRelations(List.of(
                    rel("A", "a", "B", "b"),
                    rel("B", "b", "C", "c"),
                    rel("C", "c", "D", "d")
            ));
            Set<String> affected = service.analyzeImpact("D", "d", 5);
            assertTrue(affected.size() >= 2);
        }

        @Test
        @DisplayName("深度 0 应返回空集")
        void zeroDepthReturnsEmpty() {
            service.addRelations(List.of(rel("A", "a", "B", "b")));
            Set<String> affected = service.analyzeImpact("B", "b", 0);
            assertTrue(affected.isEmpty());
        }
    }

    @Nested
    @DisplayName("并发安全")
    class ConcurrencyTest {

        @Test
        @DisplayName("并发写入不应丢数据")
        void concurrentWriteShouldNotLoseData() throws InterruptedException {
            int threads = 10;
            int perThread = 100;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch latch = new CountDownLatch(threads);

            for (int t = 0; t < threads; t++) {
                final int tid = t;
                pool.submit(() -> {
                    try {
                        for (int i = 0; i < perThread; i++) {
                            service.addRelations(List.of(
                                    rel("C" + tid, "m" + i, "Target", "method")
                            ));
                        }
                    } finally {
                        latch.countDown();
                    }
                });
            }

            assertTrue(latch.await(30, TimeUnit.SECONDS));
            pool.shutdown();

            var stats = service.getStats();
            assertEquals(threads * perThread, stats.get("totalRelations"));
        }
    }
}