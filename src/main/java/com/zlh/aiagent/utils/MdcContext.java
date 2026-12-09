package com.zlh.aiagent.utils;

import org.slf4j.MDC;

import java.util.Map;
import java.util.concurrent.Callable;

/**
 * MDC 上下文透传工具。
 *
 * <p>问题背景：{@code MDC} 基于 {@link ThreadLocal}，请求线程（Tomcat 线程）里由
 * {@code TraceIdFilter} 写入的 traceId，一旦任务被派发到 {@code sse-chat-*} 线程或
 * {@code tool-executor} 线程就丢失，导致一次请求在链路中段开始打印空 traceId，
 * 只能靠 sessionId 人工串。</p>
 *
 * <p>用法：<b>在父线程</b>调用 {@link #wrap(Runnable)} / {@link #wrap(Callable)} 拿到包装对象
 * （调用的那一刻即已快照父线程 MDC），把包装对象交给子线程执行，子线程执行前后自动恢复 / 清理。</p>
 */
public final class MdcContext {

    /** 与 {@code TraceIdFilter}、{@code ReviewTrace} 共用的 MDC key。 */
    public static final String TRACE_ID = "traceId";

    private MdcContext() {
    }

    /** 快照当前线程的 MDC（可能为 null）。 */
    public static Map<String, String> snapshot() {
        return MDC.getCopyOfContextMap();
    }

    /** 用快照恢复当前线程的 MDC；快照为空则清空。 */
    public static void restore(Map<String, String> snapshot) {
        if (snapshot == null || snapshot.isEmpty()) {
            MDC.clear();
        } else {
            MDC.setContextMap(snapshot);
        }
    }

    /** 清理当前线程 MDC。 */
    public static void clear() {
        MDC.clear();
    }

    /** 在第三方线程（如 OkHttp 回调）上绑定父线程的 traceId；null/"-" 时不做任何事。 */
    public static void bind(String traceId) {
        if (traceId != null && !"-".equals(traceId)) {
            MDC.put(TRACE_ID, traceId);
        }
    }

    /** 解除 {@link #bind(String)} 的绑定。 */
    public static void unbind() {
        MDC.remove(TRACE_ID);
    }

    /**
     * 读取当前 traceId，取不到返回 "-"。
     *
     * <p>读取时自愈：长链路中 MDC 可能被第三方组件（tracing bridge 等）清空，
     * 只要 {@link ReviewTrace} 的 ThreadLocal 上下文还在，就顺手补回 MDC，
     * 保证每一行读取 traceId 的日志（如 [LLM] -->）都能拿到正确值。</p>
     */
    public static String traceId() {
        String id = MDC.get(TRACE_ID);
        if (id == null) {
            id = ReviewTrace.current();
            if (id != null && !"-".equals(id)) {
                MDC.put(TRACE_ID, id);
            }
        }
        return (id == null || "-".equals(id)) ? "-" : id;
    }

    /**
     * 确保当前线程 MDC 中有 traceId：优先用既有值，缺失时用 {@link ReviewTrace#current()} 兜底补回。
     *
     * <p>适用于长链路中的关键节点（模型调用、子 Agent、检索前）：即使中途被第三方组件
     * 清空 MDC，只要 ThreadLocal 追溯上下文还在，下一行日志就能恢复 traceId。</p>
     */
    public static void ensure() {
        if (MDC.get(TRACE_ID) != null) {
            return;
        }
        String id = ReviewTrace.current();
        if (id != null && !"-".equals(id)) {
            MDC.put(TRACE_ID, id);
        }
    }

    /** 包装 Runnable：在父线程调用即完成快照，子线程执行时恢复 MDC、执行后清理。 */
    public static Runnable wrap(Runnable task) {
        Map<String, String> snapshot = snapshot();
        return () -> {
            restore(snapshot);
            try {
                task.run();
            } finally {
                clear();
            }
        };
    }

    /** 包装 Callable：同上，保留返回值。 */
    public static <T> Callable<T> wrap(Callable<T> task) {
        Map<String, String> snapshot = snapshot();
        return () -> {
            restore(snapshot);
            try {
                return task.call();
            } finally {
                clear();
            }
        };
    }
}
