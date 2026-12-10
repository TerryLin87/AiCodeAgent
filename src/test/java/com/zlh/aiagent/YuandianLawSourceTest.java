package com.zlh.aiagent;

import com.sun.net.httpserver.HttpServer;
import com.zlh.aiagent.config.LawApiProperties;
import com.zlh.aiagent.data.law.LawQuery;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.service.law.source.YuandianLawSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 元典数据源生产级加固测试：缓存去重、日配额降级、HTTP 异常降级、未配置不启用。
 *
 * <p>用 JDK 自带 {@link HttpServer} 起本地桩，不依赖真实元典密钥与外网。</p>
 */
class YuandianLawSourceTest {

    private HttpServer server;
    private YuandianLawSource source;
    private LawApiProperties props;

    /** 桩收到的请求数：用于断言“缓存命中不再发起远端调用” */
    private final AtomicInteger requests = new AtomicInteger();

    private volatile String stubBody = "{\"data\":[{\"lawName\":\"中华人民共和国劳动合同法\","
            + "\"articleNo\":\"第八十二条\","
            + "\"content\":\"用人单位自用工之日起超过一个月不满一年未与劳动者订立书面劳动合同的，应当向劳动者每月支付二倍的工资。\"}]}";
    private volatile int stubStatus = 200;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/search/rh_ft_search", exchange -> {
            requests.incrementAndGet();
            byte[] resp = stubBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(stubStatus, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        props = new LawApiProperties();
        LawApiProperties.Yuandian cfg = props.getYuandian();
        cfg.setEnabled(true);
        cfg.setApiKey("test-key");
        cfg.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        cfg.setTopK(5);
        cfg.setTimeoutMs(3000);
        cfg.setDailyQuota(500);

        source = new YuandianLawSource();
        setField(source, "props", props);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void searchParsesResultAndCaches() {
        List<RetrievedClause> first = source.search(query("公司没签合同能主张双倍工资吗"));
        assertEquals(1, first.size());
        assertEquals("中华人民共和国劳动合同法", first.get(0).getLawName());
        assertEquals("第八十二条", first.get(0).getArticleNo());
        assertEquals(1, requests.get());

        // 同一查询第二次：命中缓存，远端请求数不变
        List<RetrievedClause> second = source.search(query("公司没签合同能主张双倍工资吗"));
        assertEquals(1, second.size());
        assertEquals(1, requests.get());
    }

    @Test
    void dailyQuotaExceededDegradesToLocalOnly() {
        props.getYuandian().setDailyQuota(1);
        // 空结果不缓存：每次都会尝试远端
        stubBody = "{\"data\":[]}";

        assertTrue(source.search(query("问题一")).isEmpty());
        assertEquals(1, requests.get());

        // 配额已用尽：降级返回空，且不再发起远端请求
        assertTrue(source.search(query("问题二")).isEmpty());
        assertEquals(1, requests.get());
    }

    @Test
    void httpErrorDegradesToEmpty() {
        stubStatus = 500;
        assertTrue(source.search(query("问题三")).isEmpty());
        assertEquals(1, requests.get());
    }

    @Test
    void disabledWithoutApiKey() {
        props.getYuandian().setApiKey("");
        assertFalse(source.enabled());
        assertTrue(source.search(query("问题四")).isEmpty());
        assertEquals(0, requests.get());
    }

    private static LawQuery query(String keyword) {
        return LawQuery.builder().keyword(keyword).topK(5).minScore(0.3).build();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
