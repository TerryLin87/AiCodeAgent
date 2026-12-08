package com.zlh.aiagent.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.spi.FilterReply;

/**
 * MCP 心跳噪声过滤器（logback）。
 *
 * <p>MCP 客户端每 30 秒发一次 {@code ping} 保活，另有一次 {@code server/discover}
 * 能力探测与一次 {@code notifications/initialized} 握手通知；这些报文在排查业务问题时
 * 只是噪声（实测一次 45 分钟的运行里 96 条 MCP 报文中 93 条是 ping）。</p>
 *
 * <p>把本过滤器挂到控制台 / 文件 appender 上，即可丢弃上述三类报文，
 * 同时保留 {@code initialize}、{@code tools/list}、{@code tools/call} 等有排查价值的报文。</p>
 */
public class McpNoiseFilter extends Filter<ILoggingEvent> {

    @Override
    public FilterReply decide(ILoggingEvent event) {
        String msg;
        try {
            msg = event.getFormattedMessage();
        } catch (Exception e) {
            return FilterReply.NEUTRAL;
        }
        if (msg == null) {
            return FilterReply.NEUTRAL;
        }
        if (msg.contains("ping")
                || msg.contains("server/discover")
                || msg.contains("notifications/initialized")) {
            return FilterReply.DENY;
        }
        return FilterReply.NEUTRAL;
    }
}
