package com.zlh.aiagent.data.common;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.zlh.aiagent.utils.ChatMessageCodec;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import lombok.*;
import lombok.experimental.Accessors;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Agent 会话
 * 包含一次对话会话的所有状态
 *
 * <p>序列化约定：
 * chatMemory / workingMemory 标注 @JsonIgnore，只在内存里存活；
 * put 前必须调用 {@link #snapshotMessages()} 把消息拍平到 messageHistory，
 * get 后必须调用 {@link #rebuildChatMemory()} 用 messageHistory 重建 chatMemory。
 */
@Getter
@Setter
@Accessors(chain = true)
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString(exclude = {"chatMemory", "workingMemory"})
@EqualsAndHashCode(exclude = {"chatMemory", "workingMemory", "createdAt", "lastAccessAt"})
public class AgentSession {

    /** 会话保留的最大消息条数；所有 MessageWindowChatMemory 统一引用该常量。 */
    public static final int DEFAULT_MAX_MESSAGES = 50;

    /**
     * 上下文压缩触发阈值（消息条数）。
     * 必须低于 {@link #DEFAULT_MAX_MESSAGES}：先由压缩器做可控的取舍，
     * 避免消息先被窗口无差别裁掉、压缩器却永远看不到超限状态。
     */
    public static final int COMPRESS_TRIGGER_MESSAGES = 40;

    /** 压缩后至少保留的最近消息条数（Level 1 剪枝 / Level 3 摘要 / Level 4 截断共用）。 */
    public static final int COMPRESS_KEEP_RECENT = 20;

    /**
     * 会话唯一标识
     */
    private String sessionId;

    /**
     * 用户 ID（可选，用于用户隔离）
     */
    private String userId;

    /**
     * 租户 ID（可选，用于租户隔离与会话归属校验）
     */
    private String tenantId;

    /**
     * 会话创建时间
     */
    private LocalDateTime createdAt;

    /**
     * 最后访问时间（用于过期清理）
     */
    private LocalDateTime lastAccessAt;

    /**
     * 会话状态
     */
    private SessionStatus status;

    /**
     * 直接持有ChatMemory（不参与序列化）
     */
    @JsonIgnore
    @Setter(AccessLevel.PACKAGE)
    private ChatMemory chatMemory;

    /**
     * 工作记忆（当前任务的中间状态，不参与序列化）
     */
    @JsonIgnore
    @Setter(AccessLevel.PACKAGE)
    private WorkingMemory workingMemory;

    /**
     * 会话上下文（项目名、业务偏好等）
     */
    private Map<String, Object> context;

    /**
     * 可序列化的消息快照，仅用于持久化：
     * put 前由 snapshotMessages() 写入，get 后由 rebuildChatMemory() 消费
     */
    private List<String> messageHistory;

    /**
     * 当前执行状态
     */
    private ExecutionState executionState;

    public enum SessionStatus {
        ACTIVE,      // 活跃
        EXPIRED,     // 已过期
        COMPLETED,   // 已完成
        ERROR        // 异常
    }

    /**
     * 执行状态
     */
    @Data
    public static class ExecutionState {
        private String currentPhase;        // planning/executing/observing/reflecting
        private int iteration;              // 当前迭代次数
        private String lastToolCall;        // 上次调用的工具
        private String lastToolResult;      // 上次工具调用的结果
        private List<String> errorHistory;  // 错误历史
    }

    /**
     * 添加消息
     */
    public synchronized void addMessage(ChatMessage message) {
        if (this.chatMemory == null) {
            // 懒加载时若已有 messageHistory 快照，先从快照重建，避免第一次 addMessage 清空历史
            if (this.messageHistory != null && !this.messageHistory.isEmpty()) {
                rebuildChatMemory();
            } else {
                this.chatMemory = MessageWindowChatMemory.builder()
                        .maxMessages(DEFAULT_MAX_MESSAGES)
                        .build();
            }
        }
        this.chatMemory.add(message);
        this.lastAccessAt = LocalDateTime.now();
    }

    /**
     * 获取所有消息
     */
    @JsonIgnore
    public synchronized List<ChatMessage> getMessages() {
        if (this.chatMemory == null) {
            // 首次访问时若有快照则从快照恢复，避免返回空列表
            if (this.messageHistory != null && !this.messageHistory.isEmpty()) {
                rebuildChatMemory();
            } else {
                return new ArrayList<>();
            }
        }
        return this.chatMemory.messages();
    }

    /**
     * 获取最近 N 条消息
     */
    public synchronized List<ChatMessage> getRecentMessages(int n) {
        List<ChatMessage> all = getMessages();
        if (all.isEmpty()) {
            return new ArrayList<>();
        }
        int start = Math.max(0, all.size() - n);
        return new ArrayList<>(all.subList(start, all.size()));
    }

    /**
     * 获取 ChatMemory（懒加载，自动尝试从快照恢复）
     */
    public synchronized ChatMemory getChatMemory() {
        if (this.chatMemory == null) {
            if (this.messageHistory != null && !this.messageHistory.isEmpty()) {
                rebuildChatMemory();
            } else {
                this.chatMemory = MessageWindowChatMemory.builder()
                        .maxMessages(DEFAULT_MAX_MESSAGES)
                        .build();
            }
        }
        return this.chatMemory;
    }

    public synchronized void replaceChatMemory(List<ChatMessage> messages) {
        ChatMemory memory = MessageWindowChatMemory.builder()
                .maxMessages(DEFAULT_MAX_MESSAGES)
                .build();
        List<ChatMessage> aligned = alignWindowStart(messages);
        if (aligned != null) {
            for (ChatMessage msg : aligned) {
                memory.add(msg);
            }
        }
        this.chatMemory = memory;
        this.lastAccessAt = LocalDateTime.now();
    }

    /** 序列化前调用：把 chatMemory 中的消息拍平成字符串列表 */
    public synchronized void snapshotMessages() {
        this.messageHistory = ChatMessageCodec.encode(getMessages());
    }

    /** 反序列化后调用：用 messageHistory 重建 chatMemory；做窗口起点对齐，避免孤立 tool 消息 */
    public synchronized void rebuildChatMemory() {
        if (this.messageHistory == null) {
            return;
        }
        List<ChatMessage> decoded = ChatMessageCodec.decode(this.messageHistory);
        List<ChatMessage> aligned = alignWindowStart(decoded);
        ChatMemory memory = MessageWindowChatMemory.builder()
                .maxMessages(DEFAULT_MAX_MESSAGES)
                .build();
        if (aligned != null) {
            for (ChatMessage msg : aligned) {
                memory.add(msg);
            }
        }
        this.chatMemory = memory;
    }

    /**
     * 更新上下文
     */
    public synchronized void updateContext(String key, Object value) {
        if (this.context == null) {
            this.context = new ConcurrentHashMap<>();
        }
        this.context.put(key, value);
        this.lastAccessAt = LocalDateTime.now();
    }

    /**
     * 判断会话是否过期（超过30分钟无操作）
     */
    @JsonIgnore
    public boolean isExpired() {
        if (lastAccessAt == null) {
            return false;
        }
        return LocalDateTime.now().minusMinutes(30).isAfter(lastAccessAt);
    }

    /**
     * 判断会话是否达到最大消息数（防止内存溢出）
     * 阈值与 MessageWindowChatMemory.maxMessages 对齐；超过即应触发压缩或截断。
     */
    @JsonIgnore
    public boolean isFull() {
        if (this.chatMemory == null) {
            return false;
        }
        return this.chatMemory.messages().size() >= DEFAULT_MAX_MESSAGES;
    }

    /**
     * 工厂方法
     * @param sessionId
     */
    public static AgentSession createNew(String sessionId) {
        return AgentSession.builder()
                .sessionId(sessionId)
                .createdAt(LocalDateTime.now())
                .lastAccessAt(LocalDateTime.now())
                .status(SessionStatus.ACTIVE)
                .chatMemory(MessageWindowChatMemory.builder()
                        .maxMessages(DEFAULT_MAX_MESSAGES)
                        .build())
                .context(new ConcurrentHashMap<>())
                .build();
    }

    /**
     * 把消息列表的起点对齐到"合法首条消息"：
     * 若首条是 ToolExecutionResultMessage，向前回退，直到遇到带 toolExecutionRequests 的 AiMessage
     * （即把配对的 AiMessage 一起带上）；否则直接从最近的合法消息起。
     *
     * <p>目的：MessageWindowChatMemory 裁剪、反序列化重建、压缩替换时，不会把"工具结果"孤立在最前面，
     * 否则下一轮调模型会因消息序列不合法直接抛异常。
     */
    static List<ChatMessage> alignWindowStart(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return messages;
        }
        // 找到第一条不是 ToolExecutionResultMessage 的位置
        int start = 0;
        while (start < messages.size()
                && messages.get(start).type() == ChatMessageType.TOOL_EXECUTION_RESULT) {
            start++;
        }
        if (start >= messages.size()) {
            // 全是工具结果，理论上不会发生；保守返回空
            return new ArrayList<>();
        }
        // 如果首条合法消息是 AiMessage 但没有 tool_calls，说明它之前的 tool 结果已经被截掉了——
        // 这时从它开始是合法的（tool_calls 必须和紧邻的 tool 结果配对，孤立 tool 结果才是错的）。
        if (start == 0) {
            return messages;
        }
        // start 之前是若干条孤立的工具结果，直接丢弃
        return new ArrayList<>(messages.subList(start, messages.size()));
    }
}
