package com.zlh.aiagent.utils;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * ChatMessage 与字符串列表的双向编解码工具。
 * <p>
 * 为 {@link dev.langchain4j.data.message.ChatMessage} 提供序列化/反序列化能力，
 * 用于会话快照持久化（如 {@code AgentSession.messageHistory} 落 Redis）。
 * <p>
 * 序列化格式：每行一条消息，前缀标识类型：
 * <ul>
 *   <li>{@code system::<text>}           —— 系统消息</li>
 *   <li>{@code user::<text>}             —— 用户消息</li>
 *   <li>{@code ai::<text>::<jsonTools>}  —— AI 消息（含可选 toolExecutionRequests）</li>
 *   <li>{@code tool::<toolName>::<text>} —— 工具执行结果消息</li>
 * </ul>
 * 设计要点：
 * <ol>
 *   <li>带 {@code tool_calls} 的 AiMessage 必须整体保存 {@code toolExecutionRequests}，
 *       否则重建后工具调用链断裂、导致接口 400（孤立 tool 消息）。</li>
 *   <li>工具执行结果消息（ToolExecutionResultMessage）使用 {@code tool} 前缀单独编码，
 *       避免被误判为用户消息。</li>
 *   <li>未知类型的消息一律降级为 user 文本，保证容错而非抛错。</li>
 * </ol>
 */
public final class ChatMessageCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<ToolExecutionRequest>> TOOL_REQ_LIST_TYPE =
            new TypeReference<>() {};

    private ChatMessageCodec() {}

    /** 把消息列表编码为可持久化的字符串列表。 */
    public static List<String> encode(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> result = new ArrayList<>(messages.size());
        for (ChatMessage msg : messages) {
            result.add(encodeOne(msg));
        }
        return result;
    }

    /** 把字符串列表解码回消息列表；解码失败的项跳过并打 warn 日志。 */
    public static List<ChatMessage> decode(List<String> encoded) {
        if (encoded == null || encoded.isEmpty()) {
            return new ArrayList<>();
        }
        List<ChatMessage> result = new ArrayList<>(encoded.size());
        for (String line : encoded) {
            if (line == null || line.isBlank()) continue;
            try {
                ChatMessage m = decodeOne(line);
                if (m != null) result.add(m);
            } catch (Exception e) {
                // 单条坏消息不影响整体还原，跳过即可
                org.slf4j.LoggerFactory.getLogger(ChatMessageCodec.class)
                        .warn("ChatMessageCodec 解码失败，跳过该条：{}", line, e);
            }
        }
        return result;
    }

    // ---------- 单条编码 ----------

    private static String encodeOne(ChatMessage msg) {
        if (msg instanceof SystemMessage sm) {
            return "system::" + nullToEmpty(sm.text());
        }
        if (msg instanceof UserMessage um) {
            return "user::" + nullToEmpty(um.singleText());
        }
        if (msg instanceof AiMessage ai) {
            String text = nullToEmpty(ai.text());
            String toolsJson = "";
            // AiMessage 没有 hasToolCalls() 方法，直接取 toolExecutionRequests() 判空即可
            List<ToolExecutionRequest> toolReqs = ai.toolExecutionRequests();
            if (toolReqs != null && !toolReqs.isEmpty()) {
                try {
                    toolsJson = MAPPER.writeValueAsString(toolReqs);
                } catch (Exception e) {
                    // 工具调用序列化失败时降级为只存文本，保留尽可能多的信息
                    org.slf4j.LoggerFactory.getLogger(ChatMessageCodec.class)
                            .warn("AiMessage toolExecutionRequests 序列化失败，降级为纯文本", e);
                    toolsJson = "";
                }
            }
            return "ai::" + text + "::" + toolsJson;
        }
        if (msg instanceof ToolExecutionResultMessage tm) {
            // toolName :: text；id 由 LangChain4j 在内部按顺序配对，不单独存
            return "tool::" + nullToEmpty(tm.toolName()) + "::" + nullToEmpty(tm.text());
        }
        // 兜底：未知类型降级为 user 文本，避免抛错中断持久化
        return "user::" + msg.toString();
    }

    // ---------- 单条解码 ----------

    private static ChatMessage decodeOne(String line) throws Exception {
        if (line.startsWith("system::")) {
            return SystemMessage.from(line.substring("system::".length()));
        }
        if (line.startsWith("user::")) {
            return UserMessage.from(line.substring("user::".length()));
        }
        if (line.startsWith("ai::")) {
            return decodeAi(line.substring("ai::".length()));
        }
        if (line.startsWith("tool::")) {
            return decodeTool(line.substring("tool::".length()));
        }
        // 兼容旧数据：没有前缀的历史行按用户文本处理
        return UserMessage.from(line);
    }

    private static AiMessage decodeAi(String payload) throws Exception {
        // 格式：text::toolsJson；text 可能含 ::，用最后一个 :: 切分
        int sep = payload.lastIndexOf("::");
        String text;
        String toolsJson;
        if (sep < 0) {
            text = payload;
            toolsJson = "";
        } else {
            text = payload.substring(0, sep);
            toolsJson = payload.substring(sep + 2);
        }

        if (toolsJson == null || toolsJson.isBlank()) {
            return AiMessage.from(nullToEmpty(text));
        }

        List<ToolExecutionRequest> tools = parseToolRequests(toolsJson);
        if (tools == null || tools.isEmpty()) {
            // tools 字段解析不出来，回退为纯文本消息
            return AiMessage.from(nullToEmpty(text));
        }

        String t = nullToEmpty(text);
        if (t.isBlank()) {
            // 纯工具调用消息（无文本）
            return AiMessage.from(tools);
        }
        // 同时带文本和工具调用：用 builder 明确同时设置 text 与 toolExecutionRequests
        // AiMessage.from(String) 是纯文本、AiMessage.from(List) 是纯工具调用，
        // 同时带两者需要走 builder，避免不同版本签名不一致导致编译失败。
        return AiMessage.builder()
                .text(t)
                .toolExecutionRequests(tools)
                .build();
    }

    private static ToolExecutionResultMessage decodeTool(String payload) {
        // 格式：toolName::text；text 可能含 ::，用第一个 :: 切分
        int sep = payload.indexOf("::");
        String toolName;
        String text;
        if (sep < 0) {
            toolName = "unknown";
            text = payload;
        } else {
            toolName = payload.substring(0, sep);
            text = payload.substring(sep + 2);
        }
        // LangChain4j 1.x：ToolExecutionResultMessage.from(toolName, text)
        return ToolExecutionResultMessage.from(null, nullToEmpty(toolName), nullToEmpty(text));
    }

    private static List<ToolExecutionRequest> parseToolRequests(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            JsonNode arr = MAPPER.readTree(json);
            if (!arr.isArray()) return Collections.emptyList();
            List<ToolExecutionRequest> list = new ArrayList<>(arr.size());
            for (JsonNode n : arr) {
                String id = n.path("id").asText(null);
                String name = n.path("name").asText("unknown");
                String arguments = n.path("arguments").asText("{}");
                // LangChain4j 1.x 构造 ToolExecutionRequest
                ToolExecutionRequest req = ToolExecutionRequest.builder()
                        .id(id)
                        .name(name)
                        .arguments(arguments)
                        .build();
                list.add(req);
            }
            return list;
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(ChatMessageCodec.class)
                    .warn("toolExecutionRequests JSON 解析失败：{}", json, e);
            return Collections.emptyList();
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
