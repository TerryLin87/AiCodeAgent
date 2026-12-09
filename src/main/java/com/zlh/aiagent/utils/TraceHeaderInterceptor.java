package com.zlh.aiagent.utils;

import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import java.io.IOException;

/**
 * 出站 HTTP 请求的链路透传拦截器（allagent → agentmcp）。
 *
 * <p>背景：双服务联调时，合同上传 / 审查 / 下载等调用此前不带任何链路标识，
 * agentmcp 侧日志无法与本端对齐。本拦截器在每次出站请求时读取当前线程 MDC
 * 中的 traceId，写入 {@code X-Trace-Id} 头；agentmcp 侧若已按修改指令接入该头，
 * 两边日志用同一个 traceId 即可串联。</p>
 *
 * <p>取不到 traceId（如非 HTTP 请求线程）时不加头，行为与改造前一致。</p>
 */
public class TraceHeaderInterceptor implements ClientHttpRequestInterceptor {

    /** 与服务端 TraceIdFilter 约定的链路头。 */
    public static final String HEADER = "X-Trace-Id";

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body,
                                        ClientHttpRequestExecution execution) throws IOException {
        String traceId = MdcContext.traceId();
        if (traceId != null && !"-".equals(traceId) && request.getHeaders().getFirst(HEADER) == null) {
            request.getHeaders().set(HEADER, traceId);
        }
        return execution.execute(request, body);
    }
}
