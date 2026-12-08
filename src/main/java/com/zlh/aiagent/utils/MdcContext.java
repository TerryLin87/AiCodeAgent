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

    /** 读取当前 traceId，取不到返回 "-"。 */
    public static String traceId() {
        String id = MDC.get(TRACE_ID);
        return id == null ? "-" : id;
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
