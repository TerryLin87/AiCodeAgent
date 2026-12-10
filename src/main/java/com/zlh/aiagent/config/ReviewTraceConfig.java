package com.zlh.aiagent.config;

import com.zlh.aiagent.utils.ReviewTrace;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;

/**
 * 把 Spring 容器中的 {@link ObservationRegistry} 注入到静态工具类 {@link ReviewTrace}，
 * 使本地 JSONL 与 OpenTelemetry(OTLP) 两路共用同一次埋点。
 *
 * <p>说明：
 * <ul>
 *   <li>Spring Boot Actuator 必然提供 {@code ObservationRegistry} bean，故正常情况下注入成功；</li>
 *   <li>使用 {@link ObjectProvider#getIfAvailable()} 做兜底，容器中确无该 bean 时静默退化为
 *       {@link ObservationRegistry#NOOP}，不影响应用启动；</li>
 *   <li>是否真正把 span 导出到 OTLP，取决于是否引入 {@code spring-boot-starter-opentelemetry}
 *       并配置端点——两者都不需要时，本配置也不产生任何外部连接。</li>
 * </ul>
 */
@Configuration
public class ReviewTraceConfig {

    @Autowired
    public void bindObservationRegistry(ObjectProvider<ObservationRegistry> registryProvider) {
        ReviewTrace.setObservationRegistry(registryProvider.getIfAvailable());
    }
}
