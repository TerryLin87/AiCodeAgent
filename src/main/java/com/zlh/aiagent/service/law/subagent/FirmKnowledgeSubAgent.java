package com.zlh.aiagent.service.law.subagent;

import com.zlh.aiagent.data.common.subagent.SubAgentResult;
import com.zlh.aiagent.instances.subagent.ISubAgent;
import com.zlh.aiagent.service.law.KnowledgeService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 所内知识子 Agent：只做租户知识库检索，不调用大模型，返回带来源的片段。
 *
 * <p>与 legal-consultation 并行使用时，一个负责现行法条，一个负责所内制度/模板，
 * 由主 Agent 汇总，避免单个子 Agent 串行做两类互不依赖的检索。</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "agent.domain.name", havingValue = "law")
public class FirmKnowledgeSubAgent implements ISubAgent {

    @Autowired
    private KnowledgeService knowledgeService;

    private static final int TOP_K = 5;
    private static final double MIN_SCORE = 0.35;
    private static final int SNIPPET_MAX_CHARS = 600;

    @Override
    public String getName() {
        return "firm-knowledge";
    }

    @Override
    public String getDomain() {
        return "law";
    }

    @Override
    public String getCapability() {
        return "所内知识检索专家：检索律所内部制度、办案规范、合同模板与知识库文档。"
                + "当问题涉及“我们所/所内规定/内部模板/办案流程”时使用。";
    }

    @Override
    public List<String> getRoutingKeywords() {
        return List.of("所内知识", "内部知识库", "办案规范", "合同模板", "内部制度");
    }

    @Override
    public SubAgentResult execute(String task, Map<String, Object> context) {
        long start = System.currentTimeMillis();
        if (task == null || task.isBlank()) {
            return SubAgentResult.failure("检索任务为空", 0);
        }
        try {
            Map<String, Object> result = knowledgeService.search(task, TOP_K, MIN_SCORE);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) result.get("list");
            long cost = System.currentTimeMillis() - start;
            if (items == null || items.isEmpty()) {
                return SubAgentResult.success("所内知识库未检索到相关内容。", cost);
            }

            StringBuilder sb = new StringBuilder();
            sb.append("所内知识库命中 ").append(items.size()).append(" 条：\n");
            int i = 1;
            for (Map<String, Object> item : items) {
                sb.append("\n【").append(i++).append("】")
                        .append(value(item.get("title")));
                Object category = item.get("category");
                if (category != null && !String.valueOf(category).isBlank()) {
                    sb.append("（").append(category).append("）");
                }
                sb.append("  相似度=").append(value(item.get("score"))).append('\n')
                        .append(abbreviate(value(item.get("snippet")), SNIPPET_MAX_CHARS))
                        .append('\n');
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("source", "firm-knowledge");
            meta.put("hits", items.size());
            return SubAgentResult.success(sb.toString(), cost, meta);
        } catch (Exception e) {
            log.warn("所内知识检索失败: {}", e.getMessage());
            return SubAgentResult.failure("所内知识检索失败：" + e.getMessage(),
                    System.currentTimeMillis() - start);
        }
    }

    private static String value(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String abbreviate(String text, int max) {
        if (text == null) return "";
        String compact = text.replaceAll("\\s+", " ").trim();
        return compact.length() <= max ? compact : compact.substring(0, max) + "...";
    }
}
