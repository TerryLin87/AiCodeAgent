package com.zlh.aiagent.service.common;

import com.zlh.aiagent.config.DomainConfig;
import com.zlh.aiagent.data.common.execeptions.ModelCircuitOpenException;
import com.zlh.aiagent.data.common.execeptions.ModelUnavailableException;
import com.zlh.aiagent.data.common.subagent.SubAgentResult;
import com.zlh.aiagent.enums.CallType;
import com.zlh.aiagent.instances.subagent.ISubAgent;
import com.zlh.aiagent.model.DeepSeekModel;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 子 Agent 路由器。
 *
 * 路由策略：强信号关键词优先（正反双向）→ LLM 智能路由 → 兜底。
 *
 * 关键词表来源：子 Agent 自己声明为主（{@link ISubAgent#getRoutingKeywords()}），
 * DomainConfig 的 routing-keywords 仅作补充、不覆盖。
 *
 * 默认 Agent 从 {@link DomainConfig#getDefaultAgent()} 读取，不再硬编码 "explore"。
 *
 * 功能分区：
 *
 *   【A】依赖注入与核心字段</li>
 *   【B】初始化（Agent 索引与关键词表）</li>
 *   【C】路由主入口与执行</li>
 *   【D】LLM 路由</li>
 *   【E】关键词兜底路由</li>
 *   【F】任务复杂度判断</li>
 *   【G】工具方法</li>
 * </ul>
 */
@Slf4j
@Service
public class SubAgentRoutingService {

    //region 【A】依赖注入与核心字段

    @Autowired
    @Qualifier("DeepSeekModel")
    private DeepSeekModel chatModel;

    @Autowired(required = false)
    private List<ISubAgent> allAgents;

    @Autowired
    private DomainConfig domainConfig;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 路由结果：选中的 Agent + 重写后的子任务 + 选型理由 */
    public record RouteDecision(String agentName, String rewrittenTask, String reason, boolean byLlm) {}

    /** LLM 输出的缓存（不需要每次都重建） */
    private String routingPrompt;

    /** 关键词 → agent 名（子 Agent 声明为主，yml 补充为辅） */
    private final Map<String, String> strongKeywords = new LinkedHashMap<>();

    /** 反向排除关键词 → 绝对不能选的agent名（强信号：命中直接排除该子Agent） */
    private final Map<String, Set<String>> excludeKeywords = new HashMap<>();

    /** 全局MCP强信号关键词：命中直接返回空agent名，走MCP主链路，不进任何子Agent */
    private final Set<String> mcpStrongKeywords = new HashSet<>();

    private Map<String, ISubAgent> agentIndex;

    //endregion

    //region 【B】初始化（Agent 索引与关键词表）

    /** 应用启动时构建 Agent 索引与关键词表，并缓存路由 Prompt。 */
    @PostConstruct
    public void init() {
        if (allAgents == null) {
            allAgents = java.util.Collections.emptyList();
        }

        agentIndex = allAgents.stream()
                .collect(Collectors.toMap(ISubAgent::getName, a -> a, (a, b) -> a, LinkedHashMap::new));

        // 1. 主来源：各子 Agent 自己声明的关键词
        for (ISubAgent agent : allAgents) {
            List<String> keywords = agent.getRoutingKeywords();
            if (keywords == null) {
                continue;
            }
            for (String keyword : keywords) {
                strongKeywords.put(keyword, agent.getName());
            }

            // 加载各子Agent自己声明的排除关键词
            List<String> excludes = agent.getExcludeKeywords();
            if (excludes != null && !excludes.isEmpty()) {
                Set<String> excludeSet = excludeKeywords.computeIfAbsent(agent.getName(), k -> new HashSet<>());
                excludeSet.addAll(excludes.stream().map(String::toLowerCase).toList());
            }
        }
        int fromAgents = strongKeywords.size();

        // 2. 补充来源：DomainConfig 中 routing-keywords（只补，不覆盖）
        Map<String, String> extra = domainConfig == null ? null : domainConfig.getRoutingKeywords();
        int fromYml = 0;
        if (extra != null && !extra.isEmpty()) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                String keyword = e.getKey();
                String agentName = e.getValue();
                if (keyword == null || keyword.isBlank() || agentName == null || agentName.isBlank()) {
                    continue;
                }
                if (!agentIndex.containsKey(agentName)) {
                    log.warn("routing-keywords 指向不存在的 agent: '{}' -> '{}'，已忽略", keyword, agentName);
                    continue;
                }
                // 子 Agent 已声明的不覆盖
                if (strongKeywords.putIfAbsent(keyword, agentName) == null) {
                    fromYml++;
                }
            }
        }

        // 3. 加载全局MCP强信号关键词（命中直接走MCP，不进任何子Agent）
        List<String> mcpKeywords = domainConfig == null ? null : domainConfig.getMcpRoutingKeywords();
        if (mcpKeywords != null) {
            mcpStrongKeywords.addAll(mcpKeywords.stream().map(String::toLowerCase).toList());
        }
        // law域默认MCP强信号：合同审查/风险审查/输出报告/类案检索 等需要多工具调用的场景
        if (domainConfig != null && "law".equals(domainConfig.getName())) {
            mcpStrongKeywords.addAll(Arrays.asList(
                    "类案检索", "相似案例", "判例", "裁判要旨",
                    "对比合同", "合同对比", "批量审查", "上传合同",
                    // 文书起草与所内知识检索依赖主链路的本地工具，不能进咨询子 Agent
                    "起草", "律师函", "起诉状", "答辩状", "法律意见书",
                    "知识库", "我们所", "所内", "内部制度", "内部规定"
            ));
        }

        routingPrompt = buildRoutingPrompt();
        log.info("SubAgentRoutingService 初始化完成: agents={}, keywords={}（子Agent={}, yml补充={}）, mcpKeywords={}, defaultAgent={}",
                agentIndex.keySet(), strongKeywords.size(), fromAgents, fromYml, mcpStrongKeywords.size(), defaultAgentName());
    }

    //endregion

    //region 【C】路由主入口与执行

    /**
     * 主入口：给定任务，返回路由决策。
     * 路由优先级：MCP强信号 → 子Agent排除关键词 → LLM智能路由 → 关键词兜底。
     * 返回agentName为空字符串表示走MCP主链路，不使用任何子Agent。
     */
    public RouteDecision route(String task) {
        if (task == null || task.isBlank()) {
            return new RouteDecision(defaultAgentName(), task, "空任务默认 " + defaultAgentName(), false);
        }

        String lowerTask = task.toLowerCase(Locale.ROOT);

        // 0. 最高优先级：MCP强信号命中，直接走MCP主链路，不进任何子Agent
        for (String mcpKeyword : mcpStrongKeywords) {
            if (lowerTask.contains(mcpKeyword)) {
                log.info("🧭 MCP强信号命中: {} → 走MCP主链路，不进入子Agent", mcpKeyword);
                return new RouteDecision("", task, "命中MCP强信号关键词: " + mcpKeyword, false);
            }
        }

        // 只有一个子 Agent 时，直接返回，不调 LLM
        if (agentIndex.size() == 1) {
            String onlyAgent = agentIndex.keySet().iterator().next();
            return new RouteDecision(onlyAgent, task, "单子 Agent 直接返回", false);
        }

        // 1. 尝试 LLM 路由
        try {
            RouteDecision decision = routeByLlm(task);
            if (decision != null && decision.agentName() != null && !decision.agentName().isBlank()) {
                // LLM选了agent，先检查排除关键词
                String agentLower = decision.agentName().toLowerCase();
                Set<String> agentExcludes = excludeKeywords.get(agentLower);
                if (agentExcludes != null) {
                    for (String excludeWord : agentExcludes) {
                        if (lowerTask.contains(excludeWord)) {
                            log.info("🧭 LLM路由命中排除关键词: agent={}, keyword={} → 降级走MCP主链路",
                                    agentLower, excludeWord);
                            return new RouteDecision("", task, "命中" + agentLower + "排除关键词: " + excludeWord, false);
                        }
                    }
                }
                if (agentIndex.containsKey(decision.agentName())) {
                    log.info("🧭 LLM 路由 → {}（reason: {}）", decision.agentName(), decision.reason());
                    return decision;
                }
                if (decision.agentName().isBlank()) {
                    log.info("🧭 LLM 路由 → MCP主链路（reason: {}）", decision.reason());
                    return decision;
                }
                log.warn("LLM 路由到不存在的 Agent: {}，降级到关键词匹配", decision.agentName());
            }
        } catch (ModelCircuitOpenException e) {
            log.warn("LLM 路由熔断打开，直接走关键词兜底: {}", e.getMessage());
        } catch (ModelUnavailableException e) {
            log.warn("LLM 路由模型不可用，走关键词兜底: {}", e.getMessage());
        } catch (Exception e) {
            log.warn("LLM 路由失败，降级到关键词匹配: {}", e.getMessage());
        }

        // 2. 关键词兜底
        RouteDecision fallback = routeByKeywords(task);
        log.info("🧭 关键词兜底路由 → {}（reason: {}）", fallback.agentName(), fallback.reason());
        return fallback;
    }

    /**
     * 仅按强信号关键词路由（供主链路的可选自动路由使用）。
     *
     * <p>与 {@link #route(String)} 的区别：<b>不做默认兜底</b>。
     * 命中子 Agent 声明/yml 补充的关键词且未被排除时返回具体 Agent；
     * 未命中、或命中 MCP 强信号关键词、或关键词指向不存在的 Agent 时返回 null，
     * 表示继续走 MCP 主链路，避免所有请求都被默认子 Agent 截胡。</p>
     */
    public RouteDecision routeByStrongKeyword(String task) {
        if (task == null || task.isBlank() || agentIndex == null || agentIndex.isEmpty()) {
            return null;
        }
        String lower = task.toLowerCase(Locale.ROOT);

        // MCP 强信号优先：明确要走多工具主链路的场景不进子 Agent
        for (String mcpKeyword : mcpStrongKeywords) {
            if (lower.contains(mcpKeyword)) {
                return null;
            }
        }

        for (Map.Entry<String, String> e : strongKeywords.entrySet()) {
            if (!lower.contains(e.getKey().toLowerCase(Locale.ROOT))) {
                continue;
            }
            String candidate = e.getValue();
            if (!agentIndex.containsKey(candidate)) {
                continue;
            }
            Set<String> excludes = excludeKeywords.get(candidate.toLowerCase(Locale.ROOT));
            if (excludes != null && excludes.stream().anyMatch(lower::contains)) {
                continue;
            }
            return new RouteDecision(candidate, task, "关键词命中: " + e.getKey(), false);
        }
        return null;
    }

    /**
     * 便捷方法：直接执行路由后的 Agent。
     * agentName为空时返回null，告知主链路走MCP。
     */
    public SubAgentResult routeAndExecute(String task, Map<String, Object> context) {
        RouteDecision decision = route(task);
        // 空agent名 = 走MCP主链路，不执行子Agent
        if (decision.agentName() == null || decision.agentName().isBlank()) {
            return null;
        }
        return executeDecision(decision, context);
    }

    /**
     * 按已确定的决策执行子 Agent（不再二次路由）。
     * 供主链路自动路由使用：路由阶段已选定 agent，执行时不应再被 LLM 重新判定一次。
     */
    public SubAgentResult executeDecision(RouteDecision decision, Map<String, Object> context) {
        if (decision == null || decision.agentName() == null || decision.agentName().isBlank()) {
            return null;
        }
        ISubAgent target = agentIndex.get(decision.agentName());
        if (target == null) {
            String fallbackName = defaultAgentName();
            target = agentIndex.get(fallbackName);
            decision = new RouteDecision(fallbackName, decision.rewrittenTask(), "兜底", false);
        }
        if (target == null) {
            return SubAgentResult.failure("无可用子 Agent", 0);
        }
        String finalTask = decision.rewrittenTask() != null ? decision.rewrittenTask() : "";
        log.info("开始执行子 Agent [{}]，任务: {}", decision.agentName(), truncate(finalTask, 120));
        long start = System.currentTimeMillis();
        try {
            SubAgentResult result = target.execute(finalTask, context != null ? context : new HashMap<>());
            log.info("子 Agent [{}] 执行完成，耗时 {}ms，成功: {}",
                    decision.agentName(), System.currentTimeMillis() - start, result.isSuccess());
            return result;
        } catch (Exception e) {
            log.error("子 Agent [{}] 执行异常", decision.agentName(), e);
            return SubAgentResult.failure("子 Agent 执行异常: " + e.getMessage(),
                    System.currentTimeMillis() - start);
        }
    }

    /** 按名称取子 Agent，不存在返回 null（供主链路真流式执行）。 */
    public ISubAgent agentOf(String agentName) {
        return agentName == null || agentIndex == null ? null : agentIndex.get(agentName);
    }

    //endregion

    //region 【D】LLM 路由

    /** 调 LLM 做路由决策；返回 null 表示未拿到合法结果（交由关键词兜底）。
     * agent为空字符串表示走MCP主链路。
     */
    private RouteDecision routeByLlm(String task) throws JsonProcessingException {
        String prompt = routingPrompt + "\n\n【用户任务】\n" + task +
                "\n\n请严格按上述 JSON 格式输出，不要输出其他内容，不要加 markdown 围栏。";

        List<ChatMessage> messages = List.of(
                SystemMessage.from(prompt),
                UserMessage.from("请为下面这个任务选择最合适的处理方式：")
        );

        // 路由是轻量判定，走 ROUTING 档（cheap 模型），不应占用主力/推理档的配额与延迟
        ChatResponse resp = chatModel.doChat(
                ChatRequest.builder().messages(messages).build(), CallType.ROUTING, null);
        String content = resp.aiMessage().text();
        if (content == null) {
            return null;
        }

        String json = extractJson(content);
        if (json == null) {
            log.debug("LLM 路由返回中无 JSON 片段，原文: {}", truncate(content, 200));
            return null;
        }

        JsonNode node = objectMapper.readTree(json);
        String agent = text(node, "agent");
        String rewritten = text(node, "task");
        String reason = text(node, "reason");

        // 支持LLM返回agent="mcp"或空字符串表示走MCP主链路
        if ("mcp".equalsIgnoreCase(agent)) {
            agent = "";
        }
        if (agent == null) {
            agent = "";
        }
        return new RouteDecision(agent.trim().toLowerCase(),
                rewritten != null ? rewritten : task,
                reason != null ? reason : "",
                true);
    }

    /** 构建路由 Prompt：列出所有子 Agent 的能力与选择规则，要求输出固定 JSON。
     * 按当前领域动态生成规则，不再硬编码code域规则。
     */
    private String buildRoutingPrompt() {
        StringBuilder sb = new StringBuilder();
        sb.append("你是一个任务路由器。根据用户任务，选择最合适的处理方式：要么选择一个专门的子Agent处理，要么选择走MCP主链路（让大模型自主调用工具完成）。\n\n");

        sb.append("【可选处理方式】\n");
        sb.append("- name=\"mcp\": 走大模型自主工具调用链路，适合需要调用多个工具、复杂任务、需要执行操作/生成报告/审查/多步推理的场景。\n");
        for (ISubAgent a : agentIndex.values()) {
            sb.append("- name=\"").append(a.getName()).append("\": ")
                    .append(a.getCapability().replace("\n", " "))
                    .append("\n");
        }

        sb.append("\n选择规则:\n");
        // 根据当前领域生成对应规则
        String domain = domainConfig != null ? domainConfig.getName() : "code";
        if ("code".equals(domain)) {
            sb.append("1. 验证/检查/评审类代码任务选 verify；\n");
            sb.append("2. 复杂任务拆解/重构方案/多步骤实现选 plan；\n");
            sb.append("3. 搜索代码/读文件/查调用关系/看结构选 explore；\n");
            sb.append("4. 如果任务需要同时调用多个工具、执行复杂操作、生成报告，选 mcp；\n");
            sb.append("5. 如果都不明确，选 ").append(defaultAgentName()).append("。\n");
        } else if ("law".equals(domain)) {
            sb.append("1. 简单法律咨询、法条查询、法律问题解答，选 legal-consultation；\n");
            sb.append("2. 类案检索、相似案例、判例、裁判要旨，选 mcp；\n");
            sb.append("3. 如果都不明确，选 mcp。\n");
        } else {
            sb.append("1. 优先选最匹配的专门子Agent；\n");
            sb.append("2. 复杂多步任务、需要调用多个工具的任务，选 mcp；\n");
            sb.append("3. 如果都不明确，选 mcp。\n");
        }

        sb.append("\n必须严格输出下面格式的 JSON（不要 markdown、不要额外说明）:\n");
        sb.append("{\n");
        sb.append("  \"agent\": \"子Agent名字，或填mcp表示走自主工具链路\",\n");
        sb.append("  \"task\": \"重写后的任务描述（中文，具体可执行）\",\n");
        sb.append("  \"reason\": \"一句话说明为什么选它\"\n");
        sb.append("}\n");
        return sb.toString();
    }

    //endregion

    //region 【E】关键词兜底路由

    /** 关键词兜底：命中强信号词 -> 检查排除关键词 -> domainConfig 默认 Agent -> MCP兜底。
     * 返回空agent名表示走MCP主链路。
     */
    private RouteDecision routeByKeywords(String task) {
        String lower = task.toLowerCase(Locale.ROOT);

        // 1. 先扫强信号词（子 Agent 声明 + yml 补充）
        String selectedAgent = null;
        String hitKeyword = null;
        for (Map.Entry<String, String> e : strongKeywords.entrySet()) {
            if (lower.contains(e.getKey().toLowerCase(Locale.ROOT))) {
                String candidate = e.getValue();
                // 检查该agent的排除关键词
                Set<String> excludes = excludeKeywords.get(candidate.toLowerCase(Locale.ROOT));
                boolean excluded = false;
                if (excludes != null) {
                    for (String excludeWord : excludes) {
                        if (lower.contains(excludeWord)) {
                            excluded = true;
                            log.debug("关键词命中{}，但排除词{}也命中，跳过", candidate, excludeWord);
                            break;
                        }
                    }
                }
                if (!excluded && agentIndex.containsKey(candidate)) {
                    selectedAgent = candidate;
                    hitKeyword = e.getKey();
                    break;
                }
            }
        }

        if (selectedAgent != null) {
            return new RouteDecision(selectedAgent, task, "关键词命中: " + hitKeyword, false);
        }

        // 2. 默认兜底：law域默认走MCP，其他域走DomainConfig.defaultAgent
        if ("law".equals(domainConfig != null ? domainConfig.getName() : "")) {
            return new RouteDecision("", task, "law域无匹配关键词，默认走MCP", false);
        }
        String defaultAgent = defaultAgentName();
        if (agentIndex.containsKey(defaultAgent)) {
            return new RouteDecision(defaultAgent, task, "默认路由", false);
        }

        // 3. 连 defaultAgent 都没有，取第一个注册的
        if (!agentIndex.isEmpty()) {
            String first = agentIndex.keySet().iterator().next();
            return new RouteDecision(first, task, "无匹配，取第一个", false);
        }

        // 4. 一个都没有，走MCP
        return new RouteDecision("", task, "无可用子 Agent，走MCP", false);
    }

    //endregion

    //region 【F】任务复杂度判断

    /**
     * 判断任务是否"复杂"到需要先走 Plan 子 Agent。
     */
    public boolean isComplexTask(String task) {
        if (task == null) return false;
        if (task.length() > 60) return true;
        List<String> keywords = domainConfig != null && domainConfig.getComplexKeywords() != null
                ? domainConfig.getComplexKeywords()
                : Arrays.asList("分析", "重构", "方案", "实现", "修改", "影响", "怎么", "如何",
                "完整", "对比", "优化", "调试", "排查", "设计", "为什么", "原因");
        String lower = task.toLowerCase(Locale.ROOT);
        int hit = 0;
        for (String w : keywords) {
            if (lower.contains(w)) hit++;
        }
        return hit >= 2;
    }

    //endregion

    //region 【G】工具方法

    /** 从 DomainConfig 读默认 Agent，兜底 "explore" */
    private String defaultAgentName() {
        if (domainConfig != null && domainConfig.getDefaultAgent() != null
                && !domainConfig.getDefaultAgent().isBlank()) {
            return domainConfig.getDefaultAgent();
        }
        return "explore";
    }

    /** 安全取 JSON 字符串字段，空 / 缺失返回 null。 */
    private static String text(JsonNode node, String field) {
        if (node == null) return null;
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    /** 从可能带 markdown/前后说明文本的内容里抠出最外层 JSON 对象 */
    private static String extractJson(String text) {
        if (text == null) return null;
        String cleaned = text.replaceAll("(?s)```(?:json)?\\s*(.*?)\\s*```", "$1").trim();
        Matcher m = Pattern.compile("\\{[\\s\\S]*}").matcher(cleaned);
        return m.find() ? m.group() : null;
    }

    /** 超长字符串截断并加省略号，用于日志。 */
    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    //endregion
}
