package com.zlh.aiagent.service.law;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.zlh.aiagent.data.entity.law.PlaybookRule;
import com.zlh.aiagent.instances.IMcpToolInvoker;
import com.zlh.aiagent.jpa.law.PlaybookRuleRepository;
import com.zlh.aiagent.model.DeepSeekModel;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
public class PlaybookExtractorService {

    @Autowired
    private IMcpToolInvoker mcpToolInvoker;

    @Autowired
    private DeepSeekModel deepSeekModel;

    @Autowired
    private PlaybookRuleRepository playbookRuleRepository;

    /**
     * 从一份优质范本合同中，自动提取标准条款，沉淀为 Playbook 存入数据库。
     */
    public String extractAndSavePlaybook(String filePath, String contractType) {
        // 1. 走 MCP 读文件
        String contractText = mcpToolInvoker.invoke("readContractDocument", Map.of("relativePath", filePath));
        if (contractText.startsWith("文件不存在") || contractText.startsWith("解析失败")) {
            return contractText;
        }

        // 2. 构建 Prompt，强制让大模型输出 JSON 格式的 Playbook
        String prompt = String.format("""
            你是一个法律科技系统的数据结构化专家。
            请阅读以下这份高质量的【采购合同范本】，提取其中最具代表性的核心条款，将其转化为律所的标准审查规则（Playbook）。
            
            【合同文本】
            %s
            
            【输出要求】
            请严格输出一个 JSON 数组，不要输出任何 markdown 标记（如 ```json），不要输出多余解释。
            JSON 的每个元素包含以下四个字段：
            - clauseType：条款类型（如：违约责任、验收条款、争议解决、付款条款）
            - standardText：标准条款的具体要求（提炼出范本中的核心比例、期限、条件）
            - riskWarning：如果新合同偏离此标准，可能引发什么风险
            - riskLevel：风险级别（HIGH / MEDIUM / LOW）
            
            示例输出格式：
            [
              {
                "clauseType": "违约责任",
                "standardText": "逾期违约金按日万分之五（0.05%）计算，累计不超过合同总价的10%。",
                "riskWarning": "若违约金比例高于此标准，存在被法院调减风险。",
                "riskLevel": "HIGH"
              }
            ]
            """, contractText);

        ChatRequest request = ChatRequest.builder()
                .messages(java.util.List.of(
                        SystemMessage.from("你是一个只输出纯 JSON 的数据提取专家。"),
                        UserMessage.from(prompt)
                ))
                .build();

        log.info("正在调用大模型从范本中提取 Playbook...");
        ChatResponse response = deepSeekModel.doChat(request);
        String jsonStr = response.aiMessage().text().trim();

        // 3. 清洗可能自带的 markdown 标记
        jsonStr = jsonStr.replaceAll("(?s)```(?:json)?\\s*(.*?)\\s*```", "$1").trim();

        // 4. 解析 JSON 并写入 MySQL
        try {
            JSONArray array = JSON.parseArray(jsonStr);
            List<PlaybookRule> newRules = new ArrayList<>();

            // 判据版本化：本次学习产出的规则在上一次版本基础上整体 +1；
            // 规则内容一旦变化，规则集指纹即变化，历史审查结果仍可追溯到当时所用的版本。
            Integer prevMaxVersion = playbookRuleRepository.findMaxVersionByContractType(contractType);
            int learnedVersion = (prevMaxVersion == null ? 0 : prevMaxVersion) + 1;

            // 先清除该合同类型的旧规则（或根据业务做增量更新）
            List<PlaybookRule> oldRules = playbookRuleRepository.findByContractType(contractType);
            playbookRuleRepository.deleteAll(oldRules);

            for (int i = 0; i < array.size(); i++) {
                JSONObject obj = array.getJSONObject(i);
                PlaybookRule rule = new PlaybookRule();
                rule.setContractType(contractType);
                String clauseType = obj.getString("clauseType");
                rule.setClauseType(clauseType);
                rule.setStandardText(obj.getString("standardText"));
                rule.setRiskWarning(obj.getString("riskWarning"));
                rule.setRiskLevel(obj.getString("riskLevel"));
                // 稳定业务编号：规则驱动的审查据此逐条回填风险项，不随数据库自增 id 漂移
                rule.setRuleKey(contractType + ":" + (clauseType == null ? "" : clauseType));
                rule.setVersion(learnedVersion);
                newRules.add(rule);
            }

            playbookRuleRepository.saveAll(newRules);
            log.info("成功从范本中学习并沉淀了 {} 条 Playbook 规则。", newRules.size());
            return "成功学习了 " + newRules.size() + " 条核心标准规则，已存入律所 Playbook 库！";

        } catch (Exception e) {
            log.error("解析大模型提取的 JSON 失败，原始返回: {}", jsonStr, e);
            return "提取失败，大模型返回格式异常。";
        }
    }
}