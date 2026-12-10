package com.zlh.aiagent.config;

import com.zlh.aiagent.model.DeepSeekModel;
import com.zlh.aiagent.recorder.TokenUsageRecorder;
import dev.langchain4j.model.ollama.OllamaChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@Configuration
public class OllamaConfig {

    // Qwen3.6 作为主力模型（规划 + 代码生成统一）
    @Bean
    @Qualifier("qwenModel")
    @Lazy
    public OllamaChatModel qwenModel() {
        return OllamaChatModel.builder()
//                .baseUrl("http://10.246.93.25:11434")  //线下测试那台
                .baseUrl("https://openapi.bfnovel.com/ollama")  // 24G 显存那台
//                .modelName("qwen3.6:27b")               // 或 qwen3.6:35b-a3b
                .modelName("alibayram/Qwen3-30B-A3B-Instruct-2507:latest")               // 或 qwen3.6:35b-a3b
                .temperature(0.3)                       // 统一温度，兼顾创意和精确
                .numCtx(32768)                          // 32K 上下文，够处理长小说和代码
                .logRequests(true)
                .logResponses(true)
                .build();
    }

    // deepseek 的 api 会收费
    @Bean
    @Qualifier("DeepSeekModel")
    @Lazy
    public DeepSeekModel deepSeekModel(
            @Value("${deepseek.apikey}") String apiKey,
            @Value("${deepseek.api-url:}") String apiUrl,
            @Value("${deepseek.model-name:deepseek-flash}") String modelName,
            @Value("${deepseek.enable-thinking:false}") boolean enableThinking,
            @Value("${deepseek.reasoning-effort:medium}") String reasoningEffort,
            TokenUsageRecorder tokenUsageRecorder) {
        // 必须显式传入 TokenUsageRecorder，否则 tokenUsageRecorder 为 null，
        // 流式/同步的 usage 都不会落指标与 "Token usage" 日志（实测日志里一条都没有）
        return DeepSeekModel.builder()
                .apiKey(apiKey)
                .apiUrl(apiUrl)
                .modelName(modelName)
                .enableThinking(enableThinking)
                .reasoningEffort(reasoningEffort)
                .tokenUsageRecorder(tokenUsageRecorder)
                .build();
    }
}