package com.zlh.aiagent;

import com.sun.net.httpserver.HttpServer;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.service.law.LawRerankService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-Encoder 精排测试：重排顺序、截断 topK、接口失败降级、候选不足不发请求。
 *
 * <p>用 JDK 自带 {@link HttpServer} 起本地桩，不依赖 SiliconFlow 真实密钥与外网。</p>
 */
class LawRerankServiceTest {

    private HttpServer server;
    private LawRerankService service;

    private final AtomicInteger requests = new AtomicInteger();
    private volatile String stubBody = "{\"results\":["
            + "{\"index\":2,\"relevance_score\":0.98},"
            + "{\"index\":0,\"relevance_score\":0.72},"
            + "{\"index\":1,\"relevance_score\":0.41}]}";
    private volatile int stubStatus = 200;
    private volatile String lastBody;
    private volatile String lastAuth;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rerank", exchange -> {
            requests.incrementAndGet();
            lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastAuth = exchange.getRequestHeaders().getFirst("Authorization");
            byte[] resp = stubBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(stubStatus, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        service = new LawRerankService(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                "test-key", "stub-rerank", 10, 3000);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void 按精排结果重排_并截回topK() {
        List<RetrievedClause> out = service.rerank("没签劳动合同能主张双倍工资吗",
                List.of(clause("A法", "第一条"), clause("B法", "第二条"), clause("C法", "第三条")), 2);

        assertEquals(2, out.size());
        assertEquals("C法", out.get(0).getLawName());
        assertEquals("A法", out.get(1).getLawName());
        assertEquals(1, requests.get());
        assertTrue(lastAuth != null && lastAuth.startsWith("Bearer "));
        assertTrue(lastBody != null && lastBody.contains("stub-rerank"));
    }

    @Test
    void 精排接口失败_降级为本地顺序() {
        stubStatus = 500;

        List<RetrievedClause> out = service.rerank("问题",
                List.of(clause("A法", "第一条"), clause("B法", "第二条"), clause("C法", "第三条")), 2);

        assertEquals(List.of("A法", "B法"), out.stream().map(RetrievedClause::getLawName).toList());
        assertEquals(1, requests.get());
    }

    @Test
    void 候选不足topK_不发起远端调用() {
        List<RetrievedClause> out = service.rerank("问题",
                List.of(clause("A法", "第一条"), clause("B法", "第二条")), 5);

        assertEquals(2, out.size());
        assertEquals(0, requests.get());
    }

    @Test
    void 未配置密钥_不发起远端调用() {
        LawRerankService noKey = new LawRerankService(
                "http://127.0.0.1:" + server.getAddress().getPort(), "", "stub-rerank", 10, 3000);

        List<RetrievedClause> out = noKey.rerank("问题",
                List.of(clause("A法", "第一条"), clause("B法", "第二条"), clause("C法", "第三条")), 2);

        assertEquals(2, out.size());
        assertEquals(0, requests.get());
    }

    @Test
    void 候选池上限_不超过maxCandidates且至少覆盖topK() {
        assertEquals(10, service.poolSize(3, 50));
        assertEquals(3, service.poolSize(3, 3));
        assertEquals(10, service.poolSize(1, 10));
    }

    private static RetrievedClause clause(String lawName, String articleNo) {
        return new RetrievedClause(lawName + articleNo + "正文", lawName, articleNo,
                null, null, 0.5, "law", null);
    }
}
