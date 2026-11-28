package com.zlh.aiagent.service.law;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.zlh.aiagent.data.entity.law.ContractInfo;
import com.zlh.aiagent.jpa.law.ContractInfoRepository;
import com.zlh.aiagent.model.DeepSeekModel;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.function.Consumer;

@Slf4j
@Service
public class ContractReviewAgentService {

    @Autowired
    private DeepSeekModel deepSeekModel;

    @Autowired
    private ContractInfoRepository contractInfoRepository;

    private final RestTemplate restTemplate = new RestTemplate();
    private final String agentMcpBaseUrl = "http://localhost:8082/api/contract";

    /**
     * 同步合同审查接口
     */
    public String reviewContract(String filePath) {
        try {
            // 传入一个空的进度回调，因为同步接口不需要实时推送给前端
            return executeReviewPipeline(filePath, (msg) -> {});
        } catch (Exception e) {
            log.error("同步合同审查失败", e);
            return "审查失败: " + e.getMessage();
        }
    }

    /**
     * 流式合同审查接口（SSE）
     */
    public void reviewContractWithStream(String filePath, SseEmitter emitter) {
        new Thread(() -> {
            try {
                // 把 SseEmitter 的发送逻辑作为回调传进去
                String reviewContent = executeReviewPipeline(filePath, (msg) -> {
                    try {
                        emitter.send(SseEmitter.event().name("progress").data(msg));
                    } catch (Exception e) {
                        log.warn("SSE 进度推送失败: {}", e.getMessage());
                    }
                });

                emitter.send(SseEmitter.event().name("result").data(Map.of(
                        "fileName", extractFileNameFromResult(reviewContent),
                        "content", reviewContent
                )));
                emitter.complete();

            } catch (Exception e) {
                log.error("流式审查失败", e);
                try {
                    emitter.send(SseEmitter.event().name("error").data(e.getMessage()));
                    emitter.complete();
                } catch (Exception ignore) {}
            }
        }).start();
    }

    // =========================================================================================
    // 核心公共流水线（统一编排、双轮审查、落库、导出）
    // =========================================================================================
    private String executeReviewPipeline(String filePath, Consumer<String> progressCallback) {
        // 1. 读文件
        progressCallback.accept("开始解析合同...");
        String contractText = restTemplate.postForObject(
                agentMcpBaseUrl + "/read", Map.of("relativePath", filePath), String.class);
        if (contractText == null || contractText.startsWith("文件不存在")) {
            throw new RuntimeException("读取合同失败");
        }

        // 2. 切分条款
        progressCallback.accept("合同解析完毕，正在进行结构化切分...");
        Map<String, String> clausesMap = restTemplate.postForObject(
                agentMcpBaseUrl + "/split", Map.of("contractText", contractText), Map.class);
        StringBuilder clausesText = new StringBuilder();
        if (clausesMap != null) {
            clausesMap.forEach((type, text) -> clausesText.append("### ").append(type).append("\n").append(text).append("\n\n"));
        }

        // 3. 查 Playbook
        progressCallback.accept("条款切分完成，正在加载律所 Playbook 规则...");
        String playbookText = restTemplate.postForObject(
                agentMcpBaseUrl + "/playbook", Map.of("contractType", "采购合同"), String.class);

        // ==================== 第一轮：专审 Playbook ====================
        progressCallback.accept("第一轮审查：AI 正在逐条比对 Playbook 红线...");
        String playbookPromptTemplate = """
            你是一个严苛的律所法务审查专家。
            请严格比对【律所标准 Playbook】和【当前待审合同】，找出所有偏离。
            无论是否发现偏离，你必须按以下格式输出，且只能输出偏离 Playbook 的内容：
            
            ### 风险点：XXX
            - **原合同条款**：...
            - **标准要求**：...
            - **法律依据**：请调用 findRelatedLaws 工具检索相关法条（保留 [ref:xxx] 标签）
            - **修改建议**：...
            
            ==================== 输入数据 ====================
            【律所标准 Playbook】
            __PLAYBOOK_TEXT__
            
            【当前待审合同】
            __CONTRACT_TEXT__
            """;

        String playbookPrompt = playbookPromptTemplate
                .replace("__PLAYBOOK_TEXT__", playbookText)
                .replace("__CONTRACT_TEXT__", clausesText.toString());

        String playbookRisks = deepSeekModel.doChat(ChatRequest.builder()
                .messages(java.util.List.of(SystemMessage.from("你是法务审查员，严格按格式输出。"),
                        UserMessage.from(playbookPrompt))).build()).aiMessage().text();

        // ==================== 第二轮：法条合规辅助扫描（RAG） ====================
        progressCallback.accept("第二轮审查：法条合规辅助扫描找漏...");
        String auditPromptTemplate = """
            你是一个专业的法务合规专家。除了 Playbook 标准外，法律合规是底线。
            请你仔细通读以下合同，然后**强制调用 `findRelatedLaws` 工具**，检索该合同类型涉及的核心法条。
            
            基于检索到的法条，检查合同中是否存在以下**严重的法定合规风险**：
            1. 是否存在违反法律效力性强制性规定的条款（会导致合同无效的）？
            2. 是否严重缺失法律规定的必备条款（且该缺失会直接导致我方权益受损）？
            
            【★ 绝对红线 ★】
            1. 严禁将“合同未约定某事项”直接等同于“存在风险”。只有该事项的缺失会导致甲方产生实质性损失时，才可列为风险。
            2. 如果合同附件《供货清单》未提供，无法判断是否涉及软件、网络或定制开发，那么**严禁**去报“知识产权缺失”或“网络数据安全缺失”。只有合同正文明确写了涉及软件或数据，才可以报。
            3. 如果你通过法条检索和通读，认为合同不存在上述严重的法定合规风险，请**直接输出“未发现额外风险”**，严禁为了凑字数硬编造风险。
            
            如果确实发现了严重风险，请按以下格式输出：
            ### 额外风险：XXX
            - **原合同条款**：...
            - **法律依据**：必须引用 `findRelatedLaws` 检索到的结果（必须保留 [ref:xxx] 标签）
            - **修改建议**：...
            
            ==================== 输入数据 ====================
            【当前待审合同】
            __CONTRACT_TEXT__
            """;

        String auditPrompt = auditPromptTemplate.replace("__CONTRACT_TEXT__", clausesText.toString());

        String auditRisks = deepSeekModel.doChat(ChatRequest.builder()
                .messages(java.util.List.of(SystemMessage.from("你是资深合伙人，专门查漏补缺。"),
                        UserMessage.from(auditPrompt))).build()).aiMessage().text();

        // ==================== 组装最终结果 ====================
        progressCallback.accept("双层审查完成，正在生成最终红绿灯报告...");
        String reviewContent = formatFinalReport(playbookRisks, auditRisks);

        // 落库
        extractAndSaveContractInfo(filePath, contractText);

        // 4. 导出 Word
        String fileName = "合同审查报告_" + System.currentTimeMillis() + ".docx";
        String exportRes = restTemplate.postForObject(
                agentMcpBaseUrl + "/export", Map.of("fileName", fileName, "content", reviewContent), String.class);

        // 返回带文件名标识的结果（如果是同步接口，直接返回给前端；如果是流式接口，用于组装 result 事件）
        return exportRes + "\n\n" + reviewContent;
    }

    /**
     * 辅助方法：从流水线结果里提取出保存的文件名
     */
    private String extractFileNameFromResult(String result) {
        if (result != null && result.contains("文件名：")) {
            return result.split("文件名：")[1].split("\n")[0].trim();
        }
        return "合同审查报告.docx";
    }

    /**
     * 将两次独立审查的结果拼装成最终的稳定格式
     */
    private String formatFinalReport(String playbookRisks, String auditRisks) {
        // 清洗可能自带的 markdown
        playbookRisks = playbookRisks.replaceAll("^#+\\s*", "").replaceAll("风险点 \\d+：", "风险点：");
        auditRisks = auditRisks.replaceAll("^#+\\s*", "").replaceAll("额外风险 \\d+：", "额外风险：");

        // 提取数量
        int playbookCount = playbookRisks.split("风险点：").length - 1;
        int auditCount = auditRisks.split("额外风险：").length - 1;

        StringBuilder sb = new StringBuilder();
        sb.append("### 一、审查结论\n\n");
        sb.append("经双重审查，系统为您发现 **").append(playbookCount).append("** 项 Playbook 标准偏离，以及 **")
                .append(auditCount).append("** 项合伙人盲审兜底风险。\n\n");

        sb.append("### 二、Playbook 标准偏离（律所红线）\n\n");
        if (playbookCount == 0) {
            sb.append("未发现偏离。\n\n");
        } else {
            sb.append(playbookRisks.trim()).append("\n\n");
        }

        sb.append("### 三、资深合伙人盲审兜底（额外发现）\n\n");
        if (auditRisks.contains("未发现额外风险") || auditCount == 0) {
            sb.append("未发现额外风险。\n\n");
        } else {
            sb.append(auditRisks.trim()).append("\n\n");
        }

        sb.append("---\n*注：以上分析仅供参考，不构成正式法律意见。*\n");
        return sb.toString();
    }

    /**
     * 提取合同要素并存入 MySQL
     */
    private void extractAndSaveContractInfo(String filePath, String contractText) {
        try {
            String promptTemplate = """
                请从以下合同文本中提取核心商业要素。严格输出纯 JSON，不要输出任何解释或 Markdown 标记。
                字段要求（必须用以下英文字段名作为 key）：
                - partyA：甲方名称（如果没有填"未约定"）
                - partyB：乙方名称（如果没有填"未约定"）
                - contractAmount：合同总金额（纯数字，如果没有则填 0）
                - penaltyRate：违约金比例（如果有，填"万分之五"等文字；没有填"未约定"）
                - jurisdiction：争议管辖约定（如：甲方住所地法院、仲裁委等）
                - effectiveDate：合同生效日期（如：2026-11-27，如果空白填"空白"）
                
                【合同文本】
                __CONTRACT_TEXT__
                """;
            String prompt = promptTemplate.replace("__CONTRACT_TEXT__", contractText);

            ChatRequest request = ChatRequest.builder()
                    .messages(java.util.List.of(SystemMessage.from("你是一个精准的 JSON 数据提取器。"), UserMessage.from(prompt)))
                    .build();

            ChatResponse resp = deepSeekModel.doChat(request);
            String jsonStr = resp.aiMessage().text().replaceAll("(?s)```(?:json)?\\s*(.*?)\\s*```", "$1").trim();
            JSONObject json = JSON.parseObject(jsonStr);

            ContractInfo info = new ContractInfo();
            info.setFilePath(filePath);
            info.setPartyA(json.getString("partyA"));
            info.setPartyB(json.getString("partyB"));
            info.setContractAmount(json.getBigDecimal("contractAmount"));
            info.setPenaltyRate(json.getString("penaltyRate"));
            info.setJurisdiction(json.getString("jurisdiction"));
            info.setEffectiveDate(json.getString("effectiveDate"));
            info.setReviewTime(java.time.LocalDateTime.now());

            contractInfoRepository.save(info);
            log.info("成功提取并保存合同要素：甲方={}, 金额={}", info.getPartyA(), info.getContractAmount());
        } catch (Exception e) {
            log.error("提取合同要素失败，不影响主流程", e);
        }
    }
}