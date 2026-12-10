package com.zlh.aiagent;

import com.zlh.aiagent.service.common.IdempotencyService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IdempotencyServiceTest {

    private final IdempotencyService service = new IdempotencyService(10, 1000);

    @Test
    void 首次占用成功_在途重复请求被拦截() {
        String key = IdempotencyService.key("chat:sync", "req-1");

        assertTrue(service.claim(key).acquired());

        IdempotencyService.Claim duplicate = service.claim(key);
        assertFalse(duplicate.acquired());
        assertFalse(duplicate.alreadyDone());
        assertNull(duplicate.cachedPayload());
    }

    @Test
    void 完成后重复请求_回放首次结果() {
        String key = IdempotencyService.key("chat:sync", "req-2");
        service.claim(key);
        service.complete(key, "{\"response\":\"首次结果\"}");

        IdempotencyService.Claim replay = service.claim(key);
        assertFalse(replay.acquired());
        assertTrue(replay.alreadyDone());
        assertEquals("{\"response\":\"首次结果\"}", replay.cachedPayload());
    }

    @Test
    void 失败释放后_允许同一请求重试() {
        String key = IdempotencyService.key("chat:sync", "req-3");
        service.claim(key);

        service.release(key);

        assertTrue(service.claim(key).acquired());
    }

    @Test
    void 未传请求ID时不参与去重() {
        assertNull(IdempotencyService.key("chat:sync", "  "));

        assertTrue(service.claim(null).acquired());
        assertTrue(service.claim(null).acquired());
    }
}
