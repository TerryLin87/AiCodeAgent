package com.zlh.aiagent.utils;

import com.alibaba.fastjson2.JSONObject;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * 合同审查全链路追溯：本地 JSONL 与 OpenTelemetry(OTLP) 双通道。
 *
 * <p>同一次审查、同一批埋点，同时写入两个出口：
 * <ol>
 *   <li><b>本地 JSONL</b>：由独立 logger {@code REVIEW_TRACE} 经 logback 落到
 *       “按天汇总文件 + 按 traceId 单文件”，用于离线检索与两次审查 diff；</li>
 *   <li><b>OpenTelemetry(OTLP)</b>：把每个环节作为一个 Micrometer {@link Observation}，
 *       当 classpath 上存在 tracing bridge（{@code spring-boot-starter-opentelemetry}）时，
 *       Observation 会被桥接为 OTel Span，由 OTLP 导出到 Grafana Tempo / Collector
 *       及任意 OTLP 兼容后端。</li>
 * </ol>
 * 两个出口同源：一次埋点调用产生一条本地记录 + 一个 span，不重复埋点。未引入 tracing bridge 时，
 * 注册表退化为 {@link ObservationRegistry#NOOP}，行为与纯本地日志完全一致。</p>
 *
 * <p>层级遵循成熟可观测性产品（OpenTelemetry / Langfuse / LangSmith）的 Trace / Span / Event 三层模型：
 * 一次审查 = 一条 Trace，一个环节 = 一个 Span，段内的一次模型调用、重试、拦截 = 一个 Event。
 * 字段命名向 OpenTelemetry GenAI 语义约定靠拢（traceId、stage、durationMs、inCount、outCount），
 * 便于日后原样接入 Loki / ELK / Grafana，无需重写埋点。</p>
 *
 * <p>traceId 优先复用当前 MDC 中已存在的值（请求入口由 {@code TraceIdFilter} 生成），
 * 从而保证“一次 HTTP 请求 = 一个 traceId”；跨线程时由调用方从父线程取出后显式传入。</p>
 */
public final class ReviewTrace {

    /** 与 {@code TraceIdFilter} 共用的 MDC key。 */
    public static final String TRACE_ID_KEY = "traceId";

    /** OTLP 里一次审查对应一条 trace，其根 span 使用此名称。 */
    private static final String ROOT_SPAN = "contract-review";

    /** 独立 logger：仅承载结构化追溯日志，便于 logback 单独分流。 */
    private static final Logger TRACE = LoggerFactory.getLogger("REVIEW_TRACE");

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS");

    private static final ThreadLocal<Ctx> CTX = new ThreadLocal<>();

    /**
     * 观测注册表：由 Spring 容器注入（见 {@code com.zlh.aiagent.config.ReviewTraceConfig}）。
     * 缺省为 {@link ObservationRegistry#NOOP}，因此未引入 tracing bridge 时本类仍安全、无副作用。
     */
    private static volatile ObservationRegistry registry = ObservationRegistry.NOOP;

    private ReviewTrace() {
    }

    /** 由 Spring 配置类注入全局观测注册表；传 {@code null} 表示退化为 noop。 */
    public static void setObservationRegistry(ObservationRegistry r) {
        registry = (r == null) ? ObservationRegistry.NOOP : r;
    }

    /** 单次追溯的线程上下文。 */
    private static final class Ctx {
        final String traceId;
        final String scene;
        final long startMs;
        int seq;
        /** OTLP 出口的根 span（整条 trace）。 */
        Observation root;
        /** 根 scope：保持为 current，使后续环节的 observation 自动成为其子 span。 */
        Observation.Scope rootScope;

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
        Ctx c = new Ctx(id, scene);
        // 出口二：OpenTelemetry。创建根 span 并保持为当前 scope，后续环节自动挂为其子 span。
        // traceId 属于高基数数据：只能用 highCardinalityKeyValue（进 span attribute），
        // 若放进 lowCardinality 会被当作 meter tag，导致 Prometheus 同一指标 tag 集不一致而注册失败。
        try {
            c.root = Observation.createNotStarted(ROOT_SPAN, registry)
                    .lowCardinalityKeyValue("scene", nz(scene))
                    .highCardinalityKeyValue("review.traceId", id);
            c.rootScope = c.root.openScope();
        } catch (Exception ignore) {
            c.root = null;
            c.rootScope = null;
        }
        CTX.set(c);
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
        Ctx c = CTX.get();
        if (c == null) {
            return;
        }
        syncMdc(c);
        long dur = System.currentTimeMillis() - startMs;
        emit("span", stage, dur, kv);
        recordSpan(c, stage, dur, kv);
    }

    /**
     * 记录一个环节（span）：不带耗时。
     * <p>独立命名 {@code stage} 而非重载 {@code span}，避免“第二参数既可为 long 又可为 Object”
     * 造成的变参解析歧义。</p>
     */
    public static void stage(String stage, Object... kv) {
        Ctx c = CTX.get();
        if (c == null) {
            return;
        }
        syncMdc(c);
        emit("span", stage, null, kv);
        recordSpan(c, stage, null, kv);
    }

    /** 记录一个事件（event）：段内的关键动作、重试或拦截。 */
    public static void event(String stage, Object... kv) {
        Ctx c = CTX.get();
        if (c == null) {
            return;
        }
        syncMdc(c);
        emit("event", stage, null, kv);
        recordSpan(c, "event:" + nz(stage), null, kv);
    }

    /** 记录异常。 */
    public static void error(String stage, Throwable t, Object... kv) {
        Object[] merged = new Object[(kv == null ? 0 : kv.length) + 2];
        if (kv != null) {
            System.arraycopy(kv, 0, merged, 0, kv.length);
        }
        merged[merged.length - 2] = "error";
        merged[merged.length - 1] = t == null ? "" : (t.getClass().getSimpleName() + ": " + t.getMessage());
        Ctx c = CTX.get();
        if (c == null) {
            return;
        }
        syncMdc(c);
        emit("error", stage, null, merged);
        recordSpan(c, "error:" + nz(stage), null, merged);
    }

    /** 结束一次追溯：输出 trace_end（含总耗时与汇总字段），随后关闭 OTLP 根 span 并清理上下文。 */
    public static void end(Object... kv) {
        Ctx c = CTX.get();
        if (c == null) {
            return;
        }
        emit("trace_end", null, System.currentTimeMillis() - c.startMs, kv);
        closeObservation(c);
        CTX.remove();
        MDC.remove(TRACE_ID_KEY);
    }

    /** 清理线程上下文（不额外输出日志），并安全关闭未结束的 OTLP span。 */
    public static void clear() {
        Ctx c = CTX.get();
        if (c != null) {
            closeObservation(c);
        }
        CTX.remove();
        MDC.remove(TRACE_ID_KEY);
    }

    // ------------------------------------------------------------------
    // 跨线程传递：把追溯上下文从父线程带到子线程（如 tool-executor），
    // 使工具 / 检索 / MCP 里的埋点仍能写进同一条 trace，而不是静默丢弃。
    // ------------------------------------------------------------------

    /**
     * 由<b>父线程</b>在把任务派发到子线程前调用，取得上下文句柄；
     * 子线程用 {@link #restoreCtx(Object)} 恢复、用 {@link #releaseCtx()} 清理。
     * 无追溯上下文时返回 null。
     */
    public static Object captureCtx() {
        return CTX.get();
    }

    /** 在子线程恢复父线程的追溯上下文（同时同步 MDC 中的 traceId）。 */
    public static void restoreCtx(Object ctx) {
        if (ctx instanceof Ctx c) {
            CTX.set(c);
            MDC.put(TRACE_ID_KEY, c.traceId);
        }
    }

    /**
     * 子线程退出时清理本地上下文：<b>只解除本线程绑定，不关闭根 span</b>，
     * 因为根 span 归创建它的父线程所有（见 {@link #end(Object...)} / {@link #clear()}）。
     */
    public static void releaseCtx() {
        CTX.remove();
        MDC.remove(TRACE_ID_KEY);
    }

    // ------------------------------------------------------------------

    /** 关闭根 scope 与根 span；异常一律吞掉，保证追溯失败不影响主流程。 */
    private static void closeObservation(Ctx c) {
        try {
            if (c.rootScope != null) {
                c.rootScope.close();
            }
        } catch (Exception ignore) {
            // ignore
        }
        try {
            if (c.root != null) {
                c.root.stop();
            }
        } catch (Exception ignore) {
            // ignore
        }
    }

    /**
     * 出口二：为一个环节创建一次 OTLP span。
     * <p>业务字段写入 span 属性；{@code duration.ms} 记录真实环节耗时（span 自身时长趋近 0，
     * 因为本方法在环节结束后以“事后”方式记录）。tracing bridge 缺失时 {@code registry} 为 noop，
     * 本方法不产生任何副作用。</p>
     */
    private static void recordSpan(Ctx c, String stage, Long durationMs, Object... kv) {
        if (c == null || c.root == null) {
            return;
        }
        try {
            // 业务字段（session/query/refs 等）都是高基数数据：写 span attribute，不进 meter tag，
            // 否则同一 stage 名在不同调用间 tag 集不一致，Prometheus 会报 "registration failed" 并丢弃指标
            Observation o = Observation.createNotStarted(nz(stage), registry)
                    .lowCardinalityKeyValue("scene", nz(c.scene))
                    .highCardinalityKeyValue("review.traceId", c.traceId);
            if (durationMs != null) {
                o = o.highCardinalityKeyValue("duration.ms", String.valueOf(durationMs));
            }
            if (kv != null) {
                for (int i = 0; i + 1 < kv.length; i += 2) {
                    if (kv[i] == null) {
                        continue;
                    }
                    o = o.highCardinalityKeyValue(String.valueOf(kv[i]),
                            kv[i + 1] == null ? "" : String.valueOf(kv[i + 1]));
                }
            }
            // 观测的生命周期由 registry 内的处理器管理，scope 关闭时可能还原/清空 MDC；
            // 这里保护业务 traceId：埋点不应影响普通日志的 traceId 展示
            String mdcTrace = MDC.get(TRACE_ID_KEY);
            try {
                o.start().stop();
            } finally {
                if (mdcTrace == null) {
                    MDC.remove(TRACE_ID_KEY);
                } else {
                    MDC.put(TRACE_ID_KEY, mdcTrace);
                }
            }
        } catch (Exception ignore) {
            // ignore：观测失败不影响主流程
        }
    }

    /** 出口一：本地 JSONL。每条记录是一行 JSON，由 logger REVIEW_TRACE 输出。 */
    private static void emit(String kind, String stage, Long durationMs, Object... kv) {
        Ctx c = CTX.get();
        if (c == null) {
            return; // 无追溯上下文：静默
        }
        syncMdc(c);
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

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /**
     * 用追溯上下文中的 traceId 兜底同步 MDC。
     *
     * <p>背景：流式链路实测出现过 thread 内 MDC 被第三方组件（Observation/tracing bridge 等）
     * 清空、而 ThreadLocal 中的 {@link Ctx} 仍健在的情况，导致后续日志 traceId 为空、
     * SiftingAppender 把同一 trace 的记录拆到 {@code _no_trace.jsonl}。
     * 每次写出口前重新对齐 MDC，成本可忽略，却能保证“有一份 CTX 就有一致的 traceId”。</p>
     */
    private static void syncMdc(Ctx c) {
        String cur = MDC.get(TRACE_ID_KEY);
        if (cur == null || !cur.equals(c.traceId)) {
            MDC.put(TRACE_ID_KEY, c.traceId);
        }
    }

    private static String genTraceId() {
        return "rev-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
