package com.zlh.aiagent.utils;

import com.alibaba.fastjson2.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * 合同审查全链路追溯（Trace / Span / Event 三层模型）。
 *
 * <p>设计对齐成熟可观测性产品（OpenTelemetry / Langfuse / LangSmith）的层级：
 * 一次审查 = 一条 Trace，一个环节 = 一个 Span，段内的一次模型调用、重试、拦截 = 一个 Event。
 * 字段命名向 OTel GenAI 语义约定靠拢（traceId、stage、durationMs、inCount、outCount），
 * 便于日后原样接入 Loki / ELK / Grafana，无需重写埋点。</p>
 *
 * <p>输出形态：每条记录是一行 JSON（JSONL），由独立 logger {@code REVIEW_TRACE} 输出，
 * 由 logback 落到“按天汇总文件 + 按 traceId 单文件”两处；未开启追溯的链路（如法律咨询复用检索层）
 * 自动静默，不污染日志。</p>
 *
 * <p>traceId 优先复用当前 MDC 中已存在的值（由 {@code TraceIdFilter} 在请求入口生成），
 * 从而保证“一次 HTTP 请求 = 一个 traceId”，审查链路与请求日志可用同一 id 串起来。</p>
 */
public final class ReviewTrace {

    /** 与 {@code TraceIdFilter} 共用的 MDC key。 */
    public static final String TRACE_ID_KEY = "traceId";

    /** 独立 logger：仅承载结构化追溯日志，便于 logback 单独分流。 */
    private static final Logger TRACE = LoggerFactory.getLogger("REVIEW_TRACE");

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS");

    private static final ThreadLocal<Ctx> CTX = new ThreadLocal<>();

    private ReviewTrace() {
    }

    /** 单次追溯的线程上下文。 */
    private static final class Ctx {
        final String traceId;
        final String scene;
        final long startMs;
        int seq;

        Ctx(String traceId, String scene) {
            this.traceId = traceId;
            this.scene = scene;
            this.startMs = System.currentTimeMillis();
        }
    }

    /** 开始一次追溯：优先复用当前 MDC 中已有的 traceId。 */
    public static String begin(String scene) {
        return begin(scene, MDC.get(TRACE_ID_KEY));
    }

    /** 开始一次追溯，可显式传入父链路 traceId（跨线程时由调用方从父线程取出传入）。 */
    public static String begin(String scene, String parentTraceId) {
        String id = (parentTraceId != null && !parentTraceId.isBlank())
                ? parentTraceId
                : genTraceId();
        CTX.set(new Ctx(id, scene));
        MDC.put(TRACE_ID_KEY, id);
        emit("trace_start", null, null);
        return id;
    }

    /** 当前 traceId；无追溯上下文时返回 "-"。 */
    public static String current() {
        Ctx c = CTX.get();
        if (c != null) {
            return c.traceId;
        }
        String m = MDC.get(TRACE_ID_KEY);
        return m == null ? "-" : m;
    }

    /** 是否处于追溯上下文。 */
    public static boolean active() {
        return CTX.get() != null;
    }

    /** 取当前毫秒时间戳，配合 {@link #span(String, long, Object...)} 计算环节耗时。 */
    public static long mark() {
        return System.currentTimeMillis();
    }

    /** 记录一个环节（span）：带耗时与自定义字段。 */
    public static void span(String stage, long startMs, Object... kv) {
        emit("span", stage, System.currentTimeMillis() - startMs, kv);
    }

    /**
     * 记录一个环节（span）：不带耗时。
     * <p>独立命名 {@code stage} 而非重载 {@code span}，避免“第二参数既可为 long 又可为 Object”
     * 造成的变参解析歧义。</p>
     */
    public static void stage(String stage, Object... kv) {
        emit("span", stage, null, kv);
    }

    /** 记录一个事件（event）：段内的关键动作、重试或拦截。 */
    public static void event(String stage, Object... kv) {
        emit("event", stage, null, kv);
    }

    /** 记录异常。 */
    public static void error(String stage, Throwable t, Object... kv) {
        Object[] merged = new Object[(kv == null ? 0 : kv.length) + 2];
        if (kv != null) {
            System.arraycopy(kv, 0, merged, 0, kv.length);
        }
        merged[merged.length - 2] = "error";
        merged[merged.length - 1] = t == null ? "" : (t.getClass().getSimpleName() + ": " + t.getMessage());
        emit("error", stage, null, merged);
    }

    /** 结束一次追溯：输出 trace_end（含总耗时与汇总字段），随后清理 MDC 与线程上下文。 */
    public static void end(Object... kv) {
        Ctx c = CTX.get();
        if (c == null) {
            return;
        }
        emit("trace_end", null, System.currentTimeMillis() - c.startMs, kv);
        clear();
    }

    /** 清理线程上下文（不额外输出日志）。 */
    public static void clear() {
        CTX.remove();
        MDC.remove(TRACE_ID_KEY);
    }

    // ------------------------------------------------------------------

    private static void emit(String kind, String stage, Long durationMs, Object... kv) {
        Ctx c = CTX.get();
        if (c == null) {
            return; // 无追溯上下文：静默
        }
        JSONObject o = new JSONObject();
        o.put("ts", LocalDateTime.now().format(TS));
        o.put("traceId", c.traceId);
        o.put("seq", ++c.seq);
        o.put("kind", kind);
        o.put("scene", c.scene);
        if (stage != null) {
            o.put("stage", stage);
        }
        if (durationMs != null) {
            o.put("durationMs", durationMs);
        }
        if (kv != null) {
            for (int i = 0; i + 1 < kv.length; i += 2) {
                if (kv[i] == null) {
                    continue;
                }
                o.put(String.valueOf(kv[i]), kv[i + 1]);
            }
        }
        TRACE.info(o.toString());
    }

    private static String genTraceId() {
        return "rev-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
