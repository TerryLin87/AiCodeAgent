package com.zlh.aiagent.service.common;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;

/**
 * 请求幂等去重：同一个幂等键在 TTL 内只允许一个在途执行。
 *
 * <p>解决三类重复执行问题：</p>
 * <ul>
 *   <li><b>同步对话</b>：前端重试/断网重连复用同一个 requestId，直接回放首次结果；</li>
 *   <li><b>流式对话</b>：同一 requestId 在途时拒绝重复执行（单飞保护，避免双倍 token）；</li>
 *   <li><b>合同审查</b>：同一文件在途时拒绝重复提交（不依赖前端传参）。</li>
 * </ul>
 *
 * <p>实现为进程内 Caffeine 缓存：单实例部署足够；多实例部署时应替换为 Redis
 * （setIfAbsent + TTL），接口语义保持不变。</p>
 */
@Slf4j
@Service
public class IdempotencyService {

    /** 幂等键状态：RUNNING=有请求在途，DONE=已完成且结果可回放。 */
    public enum State { RUNNING, DONE }

    public record Entry(State state, String payload) {}

    /**
     * 占用结果。
     * acquired=true 表示本次可以执行；否则 alreadyDone=true 时 cachedPayload 为首次结果。
     */
    public record Claim(boolean acquired, boolean alreadyDone, String cachedPayload) {
        static Claim fresh() {
            return new Claim(true, false, null);
        }

        static Claim running() {
            return new Claim(false, false, null);
        }

        static Claim done(String payload) {
            return new Claim(false, true, payload);
        }
    }

    private final Cache<String, Entry> cache;

    public IdempotencyService(@Value("${agent.idempotency.ttl-minutes:10}") long ttlMinutes,
                              @Value("${agent.idempotency.max-entries:10000}") long maxEntries) {
        this.cache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMinutes(Math.max(1, ttlMinutes)))
                .maximumSize(Math.max(100, maxEntries))
                .build();
    }

    /**
     * 构造幂等键；原始值为空时返回 null，表示该请求不参与去重（保持旧行为）。
     */
    public static String key(String scope, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return scope + ":" + raw.trim();
    }

    /**
     * 尝试占用幂等键。
     *
     * <p>并发安全：getIfPresent 快速判断 + putIfAbsent 原子占位，两个并发请求只有一个成功。</p>
     */
    public Claim claim(String key) {
        if (key == null) {
            return Claim.fresh();
        }
        Entry existing = cache.getIfPresent(key);
        if (existing != null) {
            return classify(existing);
        }
        Entry previous = cache.asMap().putIfAbsent(key, new Entry(State.RUNNING, null));
        return previous == null ? Claim.fresh() : classify(previous);
    }

    /** 执行成功：写入可回放结果（payload 可为 null，仅表示已完成）。 */
    public void complete(String key, String payload) {
        if (key == null) {
            return;
        }
        cache.put(key, new Entry(State.DONE, payload));
    }

    /** 执行失败/未真正执行（限流、线程池拒绝）：释放占用，允许客户端重试。 */
    public void release(String key) {
        if (key == null) {
            return;
        }
        cache.invalidate(key);
    }

    /** 当前缓存条目数（监控/测试用）。 */
    public long estimatedSize() {
        return cache.estimatedSize();
    }

    private static Claim classify(Entry entry) {
        return entry.state() == State.DONE ? Claim.done(entry.payload()) : Claim.running();
    }
}
