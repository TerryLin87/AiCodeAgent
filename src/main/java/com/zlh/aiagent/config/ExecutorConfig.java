package com.zlh.aiagent.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 异步执行线程池配置。
 *
 * <p>此前 SSE 流式请求（对话、合同审查）直接 {@code new Thread}，线程数无上限、
 * 不可监控、停机时无法优雅回收。统一收敛到受管线程池：
 * 有界队列 + 明确的拒绝策略 + 停机等待，避免高并发下线程爆炸。</p>
 */
@Configuration
public class ExecutorConfig {

    /**
     * SSE 流式请求专用线程池。
     *
     * <p>队列满时采用 {@link ThreadPoolExecutor.AbortPolicy}，由调用方捕获
     * {@link java.util.concurrent.RejectedExecutionException} 后向客户端回错误事件，
     * 而不是让 Tomcat 请求线程顶替执行（CallerRunsPolicy 会拖垮 HTTP 线程池）。</p>
     */
    @Bean(name = "sseExecutor")
    public ThreadPoolTaskExecutor sseExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(32);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("sse-chat-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        return executor;
    }
}
