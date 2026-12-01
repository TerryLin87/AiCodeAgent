package com.zlh.aiagent.model;

import com.zlh.aiagent.enums.CallType;
import com.zlh.aiagent.instances.IStreamChatCallback;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;

import java.util.List;

public class DeepSeekStreamingChatModel implements StreamingChatModel {
    private final DeepSeekModel deepSeekModel;

    public DeepSeekStreamingChatModel(DeepSeekModel deepSeekModel) {
        this.deepSeekModel = deepSeekModel;
    }

    @Override
    public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
        deepSeekModel.streamChat(
                request,
                CallType.MAIN_CHAT,
                new IStreamChatCallback() {
                    @Override
                    public void onToken(String token) {
                        handler.onPartialResponse(token);
                    }
                    @Override
                    public void onCompleteToolCalls(List<ToolExecutionRequest> toolCalls) {
                        // 把工具调用请求包装成 ChatResponse 交还给 AiServices
                        AiMessage aiMsg = AiMessage.builder().toolExecutionRequests(toolCalls).build();
                        handler.onCompleteResponse(ChatResponse.builder().aiMessage(aiMsg).build());
                    }
                    @Override
                    public void onComplete() {
                        // 这里的空字符串是因为工具调用的完整响应已经在 onCompleteToolCalls 里发过了
                        handler.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("")).build());
                    }
                    @Override
                    public void onError(Throwable t) {
                        handler.onError(t);
                    }
                }
        );
    }
}