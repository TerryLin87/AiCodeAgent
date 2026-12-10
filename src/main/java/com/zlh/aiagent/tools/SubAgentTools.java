package com.zlh.aiagent.tools;

import com.zlh.aiagent.service.common.SubAgentScheduler;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 子 Agent 编排工具：让主 Agent 能一次并行委托多个互不依赖的子任务。
 */
@Slf4j
@Component
public class SubAgentTools {

    @Autowired
    @Lazy
    private SubAgentScheduler subAgentScheduler;

    @Tool("并行委托多个互不依赖的子 Agent，用于多路调研。tasksJson 是 JSON 数组，"
            + "每项含 agent 和 task，最多 3 个。可用子 Agent：legal-consultation（法条/风险）、"
            + "firm-knowledge（所内知识）、plan（任务规划）、explore（代码探索）、verify（质量验证）。"
            + "有前后依赖的任务不要并行，按顺序调用 delegateToSubAgent。")
    public String delegateMultipleSubAgents(
            @P("JSON 数组，例如 [{\"agent\":\"legal-consultation\",\"task\":\"检索...\"},"
                    + "{\"agent\":\"firm-knowledge\",\"task\":\"检索...\"}]") String tasksJson) {
        List<SubAgentScheduler.ParallelTask> tasks = new ArrayList<>();
        try {
            var root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(tasksJson);
            if (root == null || !root.isArray()) {
                return "参数必须是 JSON 数组";
            }
            if (root.size() == 0) {
                return "至少需要一个子任务";
            }
            if (root.size() > 3) {
                return "一次最多并行 3 个子 Agent";
            }
            for (var node : root) {
                String agentName = node.path("agent").asText("").trim();
                String task = node.path("task").asText("").trim();
                if (agentName.isEmpty() || task.isEmpty()) {
                    return "每个子任务都必须包含非空的 agent 和 task";
                }
                if (!subAgentScheduler.hasAgent(agentName)) {
                    return "子 Agent 不存在: " + agentName
                            + "，可用: " + subAgentScheduler.getAgentNames();
                }
                tasks.add(new SubAgentScheduler.ParallelTask(agentName, task));
            }
        } catch (Exception e) {
            return "tasksJson 解析失败: " + e.getMessage();
        }

        log.info("并行委托子 Agent: {}", tasks);
        long start = System.currentTimeMillis();
        List<SubAgentScheduler.ParallelResult> results = subAgentScheduler.delegateParallel(tasks);
        long wall = System.currentTimeMillis() - start;

        StringBuilder sb = new StringBuilder();
        sb.append("并行执行完成：").append(results.size()).append(" 路，总耗时 ")
                .append(wall).append("ms。\n");
        int i = 1;
        for (SubAgentScheduler.ParallelResult r : results) {
            sb.append("\n### ").append(i++).append(". [").append(r.agentName()).append("] ")
                    .append(truncate(r.task(), 80)).append('\n');
            if (r.result().isSuccess()) {
                sb.append(r.result().getContent());
            } else {
                sb.append("执行失败：").append(r.result().getErrorMessage());
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String truncate(String text, int max) {
        if (text == null) return "";
        String oneLine = text.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "...";
    }
}
