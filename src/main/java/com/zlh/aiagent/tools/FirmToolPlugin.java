package com.zlh.aiagent.tools;

import com.zlh.aiagent.instances.IToolPlugin;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * law 领域的本地工具：把律所知识库检索与文书起草挂到主对话 Agent 上。
 * 法条检索、合同解析等仍由 ToolsMCP 的 MCP 工具提供。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "agent.domain.name", havingValue = "law")
public class FirmToolPlugin implements IToolPlugin {

    @Autowired
    private FirmKnowledgeTools firmKnowledgeTools;

    @Autowired
    private SubAgentTools subAgentTools;

    @Override
    public String getDomainName() {
        return "law";
    }

    @Override
    public List<Object> getToolBeans() {
        return List.of(firmKnowledgeTools, subAgentTools);
    }
}
