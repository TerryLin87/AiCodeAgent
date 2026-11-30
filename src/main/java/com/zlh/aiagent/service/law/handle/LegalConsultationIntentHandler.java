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
}
