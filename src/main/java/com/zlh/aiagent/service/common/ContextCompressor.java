package com.zlh.aiagent.service.common;

import com.zlh.aiagent.config.DomainConfig;
import com.zlh.aiagent.data.common.AgentSession;
import com.zlh.aiagent.enums.CallType;
import com.zlh.aiagent.instances.IHistoryStoreService;
import com.zlh.aiagent.model.DeepSeekModel;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 上下文压缩器：按成本从低到高逐级降级，压到阈值内即停。
 *
 * <p>执行顺序（成本递增）：</p>
 * <ol>
 *   <li>Level 0 工具输出清理：把保护窗口外的长工具输出替换为占位符（零成本，体积大头）。</li>
 *   <li>实体抢救：从历史里抽取类名/方法名固化进系统提示，避免剪枝后丢失（不减体积，不参与达标判定）。</li>
 *   <li>Level 1 剪枝：丢弃最旧消息，保留最近若干条，并把最近用户原话固化进系统提示。</li>
 *   <li>Level 2 合并：把连续同角色的短消息拼接为一条。</li>
 *   <li>Level 3 摘要：调用大模型把旧消息压成结构化交接摘要。</li>
 *   <li>Level 4 硬截断：只保留系统提示 + 最近若干条，超长单条截断，最多迭代三轮直至进入阈值。</li>
 * </ol>
 *
 * <p>所有级别都不破坏“带 tool_calls 的 AiMessage + 紧随其后的工具结果消息”这一配对关系，
 * 避免下游 DeepSeek 接口因出现孤立 tool 消息而报 400。</p>
 */
@Slf4j
@Component
public class ContextCompressor {

    @Autowired
    @Qualifier("DeepSeekModel")
    private DeepSeekModel deepSeekModel;

    @Autowired
    private IHistoryStoreService historyStore;

    @Autowired
    private DomainConfig domainConfig;

    /** 压缩触发阈值：默认取会话压缩阈值常量，必须低于记忆窗口 {@link AgentSession#DEFAULT_MAX_MESSAGES}。 */
    @Getter
    @Setter
    @Value("${agent.context.max-messages:" + AgentSession.COMPRESS_TRIGGER_MESSAGES + "}")
    private int maxMessages = AgentSession.COMPRESS_TRIGGER_MESSAGES;

    @Getter
    @Setter
    @Value("${agent.context.max-tokens:8000}")
    private int maxTokens = 8000;

    /** 压缩后保留的最近消息条数，默认与会话压缩保留数常量对齐。 */
    @Getter
    @Setter
    @Value("${agent.context.keep-recent:" + AgentSession.COMPRESS_KEEP_RECENT + "}")
    private int keepRecent = AgentSession.COMPRESS_KEEP_RECENT;

    @Setter
    @Value("${agent.context.enable-summary:true}")
    private boolean enableSummary = true;

    /** 模型真实上下文窗口（token）。>0 时改用窗口占比触发，不再用固定 maxTokens。建议按实际模型窗口配置。 */
    @Getter
    @Setter
    @Value("${agent.context.max-window-tokens:0}")
    private int maxWindowTokens = 0;

    /** 触发压缩的窗口占比。仅在 max-window-tokens > 0 时生效。 */
    @Getter
    @Setter
    @Value("${agent.context.trigger-ratio:0.8}")
    private double triggerRatio = 0.8;

    /** 工具输出清理后保留的字符数，超出部分替换为占位符。 */
    @Getter
    @Setter
    @Value("${agent.context.tool-output-keep-chars:200}")
    private int toolOutputKeepChars = 200;

    /** 最近多少条消息内的工具输出不动（保护正在进行中的工具结果）。 */
    @Getter
    @Setter
    @Value("${agent.context.tool-output-protect-recent:6}")
    private int toolOutputProtectRecent = 6;

    private static final int SHORT_THRESHOLD = 100;
    private static final int MAX_MESSAGE_CHARS = 2000;
    private static final int MIN_MESSAGE_CHARS = 200;

    /** 系统提示中会复用的固定区块标记，避免多轮压缩后重复堆叠。 */
    private static final String MARK_HISTORY = "【历史用户原话（已压缩出窗口，供指代回查）】";
    private static final String MARK_ENTITY = "【关键实体】";
    private static final String MARK_SUMMARY = "【对话摘要】";
    private static final String[] BLOCK_MARKS = {MARK_HISTORY, MARK_ENTITY, MARK_SUMMARY};

    // ==================== 核心入口 ====================

    /**
     * 检查是否需要压缩。
     */
    public boolean needsCompression(String sessionId, List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return false;
        }
        if (messages.size() > maxMessages) {
            log.info("会话 {} 消息数量 {} > {}, 需要压缩", sessionId, messages.size(), maxMessages);
            return true;
        }
        long tokenBudget = resolveTokenBudget();
        int estimatedTokens = estimateTokens(messages);
        if (estimatedTokens > tokenBudget) {
            log.info("会话 {} 估算 Token {} > {}, 需要压缩", sessionId, estimatedTokens, tokenBudget);
            return true;
        }
        return false;
    }

    /**
     * 解析本轮 token 预算：优先用“模型窗口 × 触发占比”，未配置窗口时退回到固定 maxTokens。
     */
    private long resolveTokenBudget() {
        if (maxWindowTokens > 0 && triggerRatio > 0) {
            return Math.max(1L, Math.round(maxWindowTokens * triggerRatio));
        }
        return maxTokens;
    }

    /**
     * 压缩对话历史。
     */
    public List<ChatMessage> compress(String sessionId, List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) return messages;
        if (!needsCompression(sessionId, messages)) return messages;

        log.info("会话 {} 开始上下文压缩，原始消息数: {}", sessionId, messages.size());
        long startTime = System.currentTimeMillis();

        try {
            List<ChatMessage> result = messages;

            // ===== Level 0：清理过期工具输出（零成本，体积大头）=====
            result = level0CleanToolOutputs(result);
            if (done(sessionId, result, "Level 0 工具输出清理", startTime)) return result;

            // ===== 实体抢救：剪枝前先把关键实体固化进系统提示（不减体积，不参与达标判定）=====
            result = salvageKeyEntities(result);

            // ===== Level 1：剪枝 =====
            result = level1PruneOldMessages(sessionId, result);
            if (done(sessionId, result, "Level 1 剪枝", startTime)) return result;

            // ===== Level 2：合并短消息 =====
            result = level2MergeShortMessages(result);
            if (done(sessionId, result, "Level 2 合并", startTime)) return result;

            // ===== Level 3：结构化摘要 =====
            if (enableSummary && result.size() > keepRecent * 2) {
                result = level3Summarize(result);
                if (done(sessionId, result, "Level 3 摘要", startTime)) return result;
            }

            // ===== Level 4：硬截断（收尾，迭代至进入阈值或到上限）=====
            result = level4Truncate(sessionId, result);
            log.info("压缩完成 (Level 4 硬截断)，最终消息数: {}, 耗时: {}ms",
                    result.size(), System.currentTimeMillis() - startTime);
            return result;

        } catch (Exception e) {
            log.error("上下文压缩失败，降级处理", e);
            return fallbackCompress(messages);
        }
    }

    /**
     * 每级结束后的达标判定：回到阈值内即认为压缩完成。
     */
    private boolean done(String sessionId, List<ChatMessage> messages, String level, long startTime) {
        if (!needsCompression(sessionId, messages)) {
            log.info("压缩完成 ({})，消息数: {}, 耗时: {}ms",
                    level, messages.size(), System.currentTimeMillis() - startTime);
            return true;
        }
        log.debug("{} 压缩后消息数: {}", level, messages.size());
        return false;
    }

    // ==================== Level 0 ====================

    /**
     * Level 0: 把保护窗口外的长工具输出替换为占位符。
     *
     * <p>只替换消息文本，保留 id 与 toolName，从而维持 tool 消息与前面 AiMessage(tool_calls) 的配对，
     * 不破坏下游接口对消息序列的合法性校验。</p>
     */
    private List<ChatMessage> level0CleanToolOutputs(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) return messages;

        int protectFrom = Math.max(0, messages.size() - toolOutputProtectRecent);
        List<ChatMessage> result = new ArrayList<>(messages.size());
        int cleaned = 0;

        for (int i = 0; i < messages.size(); i++) {
            ChatMessage msg = messages.get(i);
            if (i < protectFrom && msg instanceof ToolExecutionResultMessage tool && tool.hasSingleText()) {
                String text = tool.text();
                if (text != null && text.length() > toolOutputKeepChars) {
                    String replaced = text.substring(0, toolOutputKeepChars)
                            + "\n...[工具输出已清理，原文 " + text.length() + " 字符]";
                    result.add(ToolExecutionResultMessage.from(tool.id(), tool.toolName(), replaced));
                    cleaned++;
                    continue;
                }
            }
            result.add(msg);
        }

        if (cleaned > 0) {
            log.info("Level 0 清理过期工具输出 {} 条", cleaned);
        }
        return result;
    }

    // ==================== 实体抢救（原 Level 4，前移到剪枝之前） ====================

    /**
     * 从历史中抽取类名/方法名固化进系统提示。该步骤不减体积，只做“剪枝前的信息抢救”。
     */
    private List<ChatMessage> salvageKeyEntities(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) return messages;

        Set<String> entities = new HashSet<>();
        for (ChatMessage msg : messages) {
            String content = getMessageContent(msg);
            if (content == null) continue;
            entities.addAll(extractClassNames(content));
            entities.addAll(extractMethodNames(content));
        }
        if (entities.isEmpty()) return messages;

        List<ChatMessage> result = new ArrayList<>(messages);
        String block = MARK_ENTITY + String.join(", ", entities);
        int sysIdx = indexOfSystemMessage(result);
        if (sysIdx >= 0) {
            String oldContent = getMessageContent(result.get(sysIdx));
            result.set(sysIdx, SystemMessage.from(upsertBlock(oldContent, MARK_ENTITY, block)));
        } else {
            result.add(0, SystemMessage.from(block));
        }
        log.debug("实体抢救：固化 {} 个关键实体", entities.size());
        return result;
    }

    // ==================== Level 1 ====================

    /**
     * Level 1: 丢弃最旧的非关键消息，同时归档并固化用户原话。
     */
    private List<ChatMessage> level1PruneOldMessages(String sessionId, List<ChatMessage> messages) {
        if (messages.size() <= maxMessages) return messages;

        List<ChatMessage> result = new ArrayList<>();
        List<ChatMessage> dropped = new ArrayList<>();
        List<String> droppedUserTexts = new ArrayList<>(); // 用于固化用户原话

        int systemIdx = indexOfSystemMessage(messages);
        if (systemIdx >= 0) {
            result.add(messages.get(systemIdx));
        }

        // 窗口起点对齐：避免窗口以孤立的工具结果消息开头
        int start = alignWindowStart(messages, Math.max(0, messages.size() - keepRecent));

        // 收集被丢弃的消息
        for (int i = 0; i < start; i++) {
            if (i != systemIdx) {
                ChatMessage msg = messages.get(i);
                dropped.add(msg);
                if (msg instanceof UserMessage) {
                    String text = getMessageContent(msg);
                    if (text != null && !text.isBlank()) {
                        // 截断，防止固化内容过长
                        if (text.length() > 200) text = text.substring(0, 200) + "...";
                        droppedUserTexts.add(text);
                    }
                }
            }
        }

        // 1. 归档所有丢弃的消息
        historyStore.saveDropped(sessionId, dropped);

        // 2. 固化用户原话（最多保留最近的 3 条）
        if (!droppedUserTexts.isEmpty()) {
            int fromIdx = Math.max(0, droppedUserTexts.size() - 3);
            List<String> recentUserTexts = droppedUserTexts.subList(fromIdx, droppedUserTexts.size());
            String fixedPrompt = MARK_HISTORY + "\n- " + String.join("\n- ", recentUserTexts);

            // 拼接到第一条 SystemMessage 中（同名区块原地替换，避免多轮累积）
            if (systemIdx >= 0 && !result.isEmpty()) {
                String oldSys = getMessageContent(result.get(0));
                result.set(0, SystemMessage.from(upsertBlock(oldSys, MARK_HISTORY, fixedPrompt)));
            } else {
                result.add(0, SystemMessage.from(fixedPrompt));
            }
            log.debug("已固化 {} 条历史用户原话到系统提示中", recentUserTexts.size());
        }

        // 保留最近的消息
        for (int i = start; i < messages.size(); i++) {
            ChatMessage msg = messages.get(i);
            if (msg instanceof SystemMessage) continue;
            result.add(msg);
        }

        // 结果太少时，补充一些旧用户消息；插到系统提示之后、最近消息之前，保持时间顺序
        if (result.size() < keepRecent + 1 && messages.size() > keepRecent + 1) {
            int insertPos = (!result.isEmpty() && result.get(0) instanceof SystemMessage) ? 1 : 0;
            for (int i = 0; i < messages.size() - keepRecent && result.size() < maxMessages; i++) {
                if (i == systemIdx) continue;
                ChatMessage msg = messages.get(i);
                if (msg instanceof UserMessage && !result.contains(msg)) {
                    result.add(insertPos, msg);
                    insertPos++;
                }
            }
        }

        return result;
    }

    // ==================== 其他 Level ====================

    private List<ChatMessage> level2MergeShortMessages(List<ChatMessage> messages) {
        if (messages.size() <= 1) return messages;

        List<ChatMessage> result = new ArrayList<>();
        List<ChatMessage> buffer = new ArrayList<>();

        for (ChatMessage msg : messages) {
            String content = getMessageContent(msg);
            boolean mergeable = !(msg instanceof SystemMessage)
                    && !(msg instanceof ToolExecutionResultMessage)
                    && !(msg instanceof AiMessage aiMsg && aiMsg.hasToolExecutionRequests())
                    && content != null
                    && content.length() < SHORT_THRESHOLD;

            if (mergeable && (buffer.isEmpty() || sameRole(buffer.get(0), msg))) {
                buffer.add(msg);
                continue;
            }

            flushBuffer(buffer, result);
            if (mergeable) {
                buffer.add(msg);
            } else {
                result.add(msg);
            }
        }
        flushBuffer(buffer, result);
        return result;
    }

    private List<ChatMessage> level3Summarize(List<ChatMessage> messages) {
        if (messages.size() <= keepRecent + 1) return messages;

        int systemIdx = indexOfSystemMessage(messages);
        String systemPrompt = systemIdx >= 0 ? getMessageContent(messages.get(systemIdx)) : "";

        List<ChatMessage> toSummarize = new ArrayList<>();
        List<ChatMessage> recent = new ArrayList<>();

        int endIdx = Math.max(0, messages.size() - keepRecent);
        for (int i = 0; i < endIdx; i++) {
            if (i != systemIdx) toSummarize.add(messages.get(i));
        }
        for (int i = endIdx; i < messages.size(); i++) {
            if (i != systemIdx) recent.add(messages.get(i));
        }

        if (toSummarize.size() <= 2) return messages;

        log.info("生成摘要，消息数: {}", toSummarize.size());
        String summary = generateSummary(toSummarize);
        log.debug("摘要长度: {} 字符", summary.length());

        List<ChatMessage> result = new ArrayList<>();
        String combinedSystem = upsertBlock(systemPrompt, MARK_SUMMARY, MARK_SUMMARY + "\n" + summary);
        result.add(SystemMessage.from(combinedSystem.trim()));
        result.addAll(recent);
        return result;
    }

    /**
     * Level 4: 硬截断兜底。保留系统提示 + 最近若干条、超长单条截断；
     * 若一轮之后仍超出阈值，则收紧字符上限与保留条数继续截，最多三轮。
     */
    private List<ChatMessage> level4Truncate(String sessionId, List<ChatMessage> messages) {
        int charLimit = MAX_MESSAGE_CHARS;
        int keep = keepRecent;
        List<ChatMessage> result = hardTruncate(messages, charLimit, keep);

        int round = 1;
        while (needsCompression(sessionId, result) && round < 3 && keep > 2) {
            charLimit = Math.max(MIN_MESSAGE_CHARS, charLimit / 2);
            keep = Math.max(2, keep - 1);
            result = hardTruncate(result, charLimit, keep);
            round++;
        }

        if (needsCompression(sessionId, result)) {
            log.warn("会话 {} 硬截断 {} 轮后仍超出阈值，当前消息数: {}", sessionId, round, result.size());
        }
        return result;
    }

    private List<ChatMessage> hardTruncate(List<ChatMessage> messages, int charLimit, int keep) {
        List<ChatMessage> result = new ArrayList<>();

        int systemIdx = indexOfSystemMessage(messages);
        if (systemIdx >= 0) result.add(truncateMessage(messages.get(systemIdx), charLimit));

        int start = alignWindowStart(messages, Math.max(0, messages.size() - keep));
        for (int i = start; i < messages.size(); i++) {
            ChatMessage msg = messages.get(i);
            if (msg instanceof SystemMessage) continue;
            result.add(truncateMessage(msg, charLimit));
        }
        return result;
    }

    /**
     * 单条消息超长截断；工具消息保留 id/toolName，带 tool_calls 的 AiMessage 原样保留以维持配对。
     */
    private ChatMessage truncateMessage(ChatMessage msg, int charLimit) {
        if (msg instanceof ToolExecutionResultMessage tool) {
            if (!tool.hasSingleText()) return msg;
            String text = tool.text();
            if (text != null && text.length() > charLimit) {
                return ToolExecutionResultMessage.from(tool.id(), tool.toolName(),
                        text.substring(0, charLimit) + "\n...[内容已截断]");
            }
            return msg;
        }
        if (msg instanceof AiMessage aiMsg && aiMsg.hasToolExecutionRequests()) {
            // 截掉正文会连同 tool_calls 一起丢失，导致后续工具结果成为孤立消息，故原样保留
            return msg;
        }
        String content = getMessageContent(msg);
        if (content != null && content.length() > charLimit) {
            String cut = content.substring(0, charLimit) + "\n... (内容已截断)";
            if (msg instanceof SystemMessage) return SystemMessage.from(cut);
            if (msg instanceof UserMessage) return UserMessage.from(cut);
            if (msg instanceof AiMessage) return AiMessage.from(cut);
        }
        return msg;
    }

    // ==================== 辅助方法 ====================

    public String compressToSummary(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) return "";
        if (!needsCompression(null, messages)) return formatMessagesAsText(messages);

        log.info("生成对话摘要，原始消息数: {}", messages.size());
        try {
            int systemIdx = indexOfSystemMessage(messages);
            List<ChatMessage> toSummarize = new ArrayList<>();
            List<ChatMessage> recent = new ArrayList<>();

            int endIdx = Math.max(0, messages.size() - keepRecent);
            for (int i = 0; i < endIdx; i++) {
                if (i != systemIdx) toSummarize.add(messages.get(i));
            }
            for (int i = endIdx; i < messages.size(); i++) {
                if (i != systemIdx) recent.add(messages.get(i));
            }

            String summary = generateSummary(toSummarize);
            String recentText = formatMessagesAsText(recent);
            return MARK_SUMMARY + "\n" + summary + "\n\n【最近对话】\n" + recentText;
        } catch (Exception e) {
            log.error("生成摘要失败", e);
            return formatMessagesAsText(messages);
        }
    }

    private String formatMessagesAsText(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (ChatMessage msg : messages) {
            if (msg instanceof SystemMessage) continue;
            String content = getMessageContent(msg);
            if (content != null && !content.isEmpty()) {
                sb.append("[").append(roleName(msg)).append("] ").append(content).append("\n");
            }
        }
        return sb.toString();
    }

    private void flushBuffer(List<ChatMessage> buffer, List<ChatMessage> out) {
        if (buffer.isEmpty()) return;
        out.add(mergeBuffer(buffer));
        buffer.clear();
    }

    private boolean sameRole(ChatMessage a, ChatMessage b) {
        return (a instanceof UserMessage && b instanceof UserMessage)
                || (a instanceof AiMessage && b instanceof AiMessage);
    }

    private ChatMessage mergeBuffer(List<ChatMessage> buffer) {
        if (buffer.size() == 1) return buffer.get(0);
        String merged = buffer.stream().map(this::getMessageContent)
                .filter(Objects::nonNull).collect(Collectors.joining(" | "));
        if (buffer.get(0) instanceof AiMessage) return AiMessage.from("[合并] " + merged);
        return UserMessage.from("[合并] " + merged);
    }

    private int estimateTokens(List<ChatMessage> messages) {
        int total = 0;
        for (ChatMessage msg : messages) total += estimateTokens(getMessageContent(msg));
        return total;
    }

    private int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        int cjk = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3000 && c <= 0x303F) || (c >= 0xFF00 && c <= 0xFFEF)) {
                cjk++;
            }
        }
        return cjk + (int) Math.ceil((text.length() - cjk) * 0.3);
    }

    private String getMessageContent(ChatMessage message) {
        if (message == null) return null;
        if (message instanceof SystemMessage) return ((SystemMessage) message).text();
        if (message instanceof UserMessage) return ((UserMessage) message).singleText();
        if (message instanceof AiMessage) return ((AiMessage) message).text();
        if (message instanceof ToolExecutionResultMessage) {
            ToolExecutionResultMessage tool = (ToolExecutionResultMessage) message;
            return tool.hasSingleText() ? tool.text() : null;
        }
        return null;
    }

    private String roleName(ChatMessage msg) {
        if (msg instanceof UserMessage) return "用户";
        if (msg instanceof AiMessage) return "助手";
        if (msg instanceof ToolExecutionResultMessage) return "工具";
        return "系统";
    }

    private int indexOfSystemMessage(List<ChatMessage> messages) {
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i) instanceof SystemMessage) return i;
        }
        return -1;
    }

    /**
     * 把窗口起点从孤立的工具结果消息向前回退，保证不出现“以 tool 消息开头”的非法序列。
     */
    private int alignWindowStart(List<ChatMessage> messages, int start) {
        while (start > 0 && messages.get(start) instanceof ToolExecutionResultMessage) {
            start--;
        }
        return start;
    }

    /**
     * 在系统提示中写入/替换某个固定区块（同名区块原地更新，避免多轮压缩后重复堆叠）。
     */
    private String upsertBlock(String text, String mark, String block) {
        if (text == null) text = "";
        int start = text.indexOf(mark);
        if (start < 0) {
            return text.isBlank() ? block : text.stripTrailing() + "\n\n" + block;
        }
        int end = text.length();
        for (String other : BLOCK_MARKS) {
            if (other.equals(mark)) continue;
            int p = text.indexOf(other, start + mark.length());
            if (p >= 0 && p < end) end = p;
        }
        String head = text.substring(0, start);
        String tail = text.substring(end);
        return (head + block + "\n\n" + tail).stripTrailing();
    }

    private String generateSummary(List<ChatMessage> messages) {
        String content = messages.stream()
                .map(msg -> roleName(msg) + ": " + getMessageContent(msg))
                .collect(Collectors.joining("\n"));

        String template = (domainConfig != null && domainConfig.getSummaryPromptTemplate() != null
                && !domainConfig.getSummaryPromptTemplate().isBlank())
                ? domainConfig.getSummaryPromptTemplate()
                : """
              请把下面的对话压缩成一份结构化交接摘要，用于后续任务接手；不要逐句复述，不要丢失关键数字、报错原文与文件路径。
              严格按以下四段输出，某段没有内容就写“无”：
              【任务目标】用户最终要完成什么
              【已完成的决策】已确定的方案、结论及其理由
              【未解决的问题】遗留的 bug、报错、阻塞点
              【下一步】待办事项与当前进度

              对话内容：
              {content}

              摘要：
              """;

        String prompt = template.replace("{content}", content);

        try {
            ChatRequest req = ChatRequest.builder().messages(List.of(UserMessage.from(prompt))).build();
            ChatResponse resp = deepSeekModel.doChat(req, CallType.SUMMARY, null);
            String summary = resp.aiMessage().text();
            if (summary != null && summary.length() > 500) summary = summary.substring(0, 500);
            return summary;
        } catch (Exception e) {
            log.error("生成摘要失败", e);
            return "【摘要生成失败，请查看原始对话】";
        }
    }

    private List<String> extractClassNames(String text) {
        List<String> results = new ArrayList<>();
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(
                "\\b([A-Z][a-zA-Z0-9]+(Service|Controller|Manager|Util|Helper|Repository|Entity|DTO|VO|DAO))\\b");
        java.util.regex.Matcher matcher = pattern.matcher(text);
        while (matcher.find()) results.add(matcher.group(1));
        return results;
    }

    private List<String> extractMethodNames(String text) {
        List<String> results = new ArrayList<>();
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(
                "\\b([a-z][a-zA-Z0-9]*(ById|ByName|ByUser|find|get|set|create|update|delete|save|list)\\w*)\\b");
        java.util.regex.Matcher matcher = pattern.matcher(text);
        while (matcher.find()) results.add(matcher.group(1));
        return results;
    }

    private List<ChatMessage> fallbackCompress(List<ChatMessage> messages) {
        log.warn("使用降级压缩方案");
        List<ChatMessage> result = new ArrayList<>();
        int systemIdx = indexOfSystemMessage(messages);
        if (systemIdx >= 0) result.add(messages.get(systemIdx));

        int start = alignWindowStart(messages, Math.max(0, messages.size() - keepRecent));
        for (int i = start; i < messages.size(); i++) {
            ChatMessage msg = messages.get(i);
            if (msg instanceof SystemMessage) continue;
            result.add(msg);
        }
        return result;
    }
}
