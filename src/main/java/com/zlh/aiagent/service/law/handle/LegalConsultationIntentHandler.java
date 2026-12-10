package com.zlh.aiagent.service.law.handle;

import com.zlh.aiagent.data.common.CommonIntentResult;
import com.zlh.aiagent.data.common.subagent.SubAgentResult;
import com.zlh.aiagent.instances.IIntentHandler;
import com.zlh.aiagent.instances.subagent.ISubAgent;
import com.zlh.aiagent.service.common.SubAgentRoutingService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
@ConditionalOnProperty(name = "agent.domain.name", havingValue = "law")
public class LegalConsultationIntentHandler implements IIntentHandler {

    @Autowired
    private SubAgentRoutingService subAgentRoutingService;

    @Autowired
    @Qualifier("legalConsultationSubAgent")
    private ISubAgent legalConsultationSubAgent;

    @Override
    public String getName() {
        return "legal-consultation";
    }

    @Override
    public boolean matches(String message) {
        if (message == null || message.isBlank()) return false;
        // 命中“所内知识/多工具/并行委托”等强信号时，交给主 Agent 的工具链路，
        // 否则会被咨询子 Agent 截胡，导致工具型任务（如并行子 Agent）不可用。
        if (subAgentRoutingService.routeByStrongKeyword(message) == null) {
            return false;
        }
        String lower = message.toLowerCase();
        return legalConsultationSubAgent.getRoutingKeywords().stream()
                .anyMatch(k -> lower.contains(k.toLowerCase()));
    }

    @Override
    public CommonIntentResult handle(String sessionId, String message, Map<String, Object> context) {
        SubAgentResult result = subAgentRoutingService.routeAndExecute(message, context);
        if (result == null || !result.isSuccess()) {
            return CommonIntentResult.skip();
        }
        return CommonIntentResult.reply(result.getContent());
    }

    /**
     * 流式场景：直接把法务咨询子 Agent 交给外层做真流式执行，
     * 由它逐 token 下发并登记引用。
     */
    @Override
    public ISubAgent getStreamSubAgent(String message) {
        return legalConsultationSubAgent;
    }
}
