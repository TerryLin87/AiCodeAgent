package com.zlh.aiagent.service.law;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.zlh.aiagent.data.entity.law.ContractInfo;
import com.zlh.aiagent.data.entity.law.RiskItem;
import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.enums.CallType;
import com.zlh.aiagent.jpa.law.ContractInfoRepository;
import com.zlh.aiagent.jpa.law.RiskItemRepository;
import com.zlh.aiagent.model.DeepSeekModel;
import com.zlh.aiagent.tools.AgentTools;
import com.zlh.aiagent.utils.RiskReportParser;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

@Slf4j
@Service
public class ContractReviewAgentService {

    @Autowired
    private DeepSeekModel deepSeekModel;

    @Autowired
    private ContractInfoRepository contractInfoRepository;

    @Autowired
    private RiskItemRepository riskItemRepository;

    /** 法条检索：审查前先做一次确定性预检索，把法条清单直接喂给模型（不再依赖模型自己“调工具”）。 */
    @Autowired
    private LawRetrievalService lawRetrievalService;

    /** 引用缓存：把预检索到的法条登记进去，前端才能用 sourceId 反查法条详情。 */
    @Autowired(required = false)
    private AgentTools agentTools;

    private final RestTemplate restTemplate = new RestTemplate();
    private final String agentMcpBaseUrl = "http://localhost:8082/api/contract";

    /**
     * 预检索用的法条查询词。
     *
     * <p>固定清单 = 检索结果可复现，是“同样的合同两次结果不同”的根治手段之一；
     * 覆盖采购/买卖合同审查的常规维度：违约金、验收与质量异议、管辖、标的与必备条款。</p>
     */
    private static final List<String> LAW_REF_QUERIES = List.of(
            "合同违约金过高 予以适当减少",
            "买卖合同 标的物质量 检验期限 质量保证期",
            "买卖合同 交货 验收 异议期",
            "合同争议解决 协议管辖 人民法院",
            "合同必备条款 标的 数量 价款",
            "合同成立 生效 书面形式"
    );
    /** 每类查询取几条、相似度阈值 */
    private static final int LAW_REF_TOPK = 3;
    private static final double LAW_REF_MIN_SCORE = 0.3;

    /**
     * 同步合同审查接口。
     * 返回体 = 审查报告正文（不含 token 信息，token 已落库到 ContractInfo）。
     */
    public String reviewContract(String filePath) {
        try {
            ReviewPipelineResult result = executeReviewPipeline(filePath, (msg) -> {});
            return result.content;
        } catch (Exception e) {
            log.error("同步合同审查失败", e);
            return "审查失败: " + e.getMessage();
        }
    }

    /**
     * 流式合同审查接口（SSE）。
     * result 事件里带 token 与结构化风险列表，前端可以直接展示。
     */
    public void reviewContractWithStream(String filePath, SseEmitter emitter) {
        new Thread(() -> {
            try {
                ReviewPipelineResult result = executeReviewPipeline(filePath, (msg) -> {
                    try {
                        emitter.send(SseEmitter.event().name("progress").data(msg));
                    } catch (Exception e) {
                        log.warn("SSE 进度推送失败: {}", e.getMessage());
                    }
                });

                Map<String, Object> payload = new HashMap<>();
                payload.put("fileName", result.fileName);
                payload.put("content", result.content);
                payload.put("promptTokens", result.promptTokens);
                payload.put("completionTokens", result.completionTokens);
                payload.put("totalTokens", result.promptTokens + result.completionTokens);
                // ★ 结构化风险清单：前端可直接渲染风险卡片、定位合同原文
                payload.put("risks", result.risks);

                emitter.send(SseEmitter.event().name("result").data(payload));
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
    // 核心公共流水线：统一编排、双轮审查、token 累加、落库、导出
    // =========================================================================================
    private ReviewPipelineResult executeReviewPipeline(String filePath, Consumer<String> progressCallback) {
        // 0. token 累加器：整条流水线共用，三次大模型调用都往里累加
        int[] tokenAcc = new int[]{0, 0};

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

        // 3.5 预检索法条清单：确定性 RAG，直接喂给模型（替代此前“让模型自己调 findRelatedLaws”的假调用）
        progressCallback.accept("正在检索相关法条，作为本次审查的法律依据...");
        List<RetrievedClause> lawRefs = retrieveLawRefs();
        String lawRefBlock = buildLawRefBlock(lawRefs);
        if (agentTools != null) {
            try {
                agentTools.registerCitations(lawRefs);   // 登记引用缓存，供前端按 sourceId 反查法条详情
            } catch (Exception e) {
                log.warn("登记法条引用缓存失败: {}", e.getMessage());
            }
        }
        log.info("合同审查法条预检索完成: 命中 {} 条", lawRefs.size());

        // ==================== 第一轮：专审 Playbook ====================
        progressCallback.accept("第一轮审查：AI 正在逐条比对 Playbook 红线...");
        String playbookPromptTemplate = """
            你是一个严苛的律所法务审查专家。
            请严格比对【律所标准 Playbook】和【当前待审合同】，找出所有偏离。
            无论是否发现偏离，你必须按以下格式输出，且只能输出偏离 Playbook 的内容：
            
            ### 风险点：XXX【风险等级】
            （必须把【风险等级】替换为【高风险】【中风险】【低风险】之一，逐条按“是否会导致我方实质损失”判断，不得三条全写同一档，也不得省略等级标记）
            - **原合同条款**：...
            - **标准要求**：...
            - **法律依据**：只能引用下方【参考法条清单】中已列出的法条，并原样保留其 [ref:xxx] 标签；清单里没有的禁止编造条文号，写“（清单中未收录对应条文）”
            - **修改建议**：...
            
            ==================== 输入数据 ====================
            【参考法条清单】
            __LAW_REF__

            【律所标准 Playbook】
            __PLAYBOOK_TEXT__
            
            【当前待审合同】
            __CONTRACT_TEXT__
            """;

        String playbookPrompt = playbookPromptTemplate
                .replace("__PLAYBOOK_TEXT__", playbookText)
                .replace("__LAW_REF__", lawRefBlock)
                .replace("__CONTRACT_TEXT__", clausesText.toString());

        ChatRequest reviewReq1 = ChatRequest.builder()
                .messages(java.util.List.of(SystemMessage.from("你是法务审查员，严格按格式输出。"),
                        UserMessage.from(playbookPrompt)))
                .build();
        ChatResponse resp1 = deepSeekModel.doChat(reviewReq1, CallType.CONTRACT_REVIEW, null);
        accumulate(tokenAcc, resp1);
        String playbookRisks = resp1.aiMessage().text();

        // ==================== 第二轮：法条合规辅助扫描（RAG） ====================
        progressCallback.accept("第二轮审查：法条合规辅助扫描找漏...");
        String auditPromptTemplate = """
            你是一个专业的法务合规专家。除了 Playbook 标准外，法律合规是底线。
            请你仔细通读以下合同，并对照下方【参考法条清单】中已检索到的核心法条。
            
            基于检索到的法条，检查合同中是否存在以下**严重的法定合规风险**：
            1. 是否存在违反法律效力性强制性规定的条款（会导致合同无效的）？
            2. 是否严重缺失法律规定的必备条款（且该缺失会直接导致我方权益受损）？
            
            【★ 绝对红线 ★】
            1. 严禁将“合同未约定某事项”直接等同于“存在风险”。只有该事项的缺失会导致甲方产生实质性损失时，才可列为风险。
            2. 如果合同附件《供货清单》未提供，无法判断是否涉及软件、网络或定制开发，那么**严禁**去报“知识产权缺失”或“网络数据安全缺失”。只有合同正文明确写了涉及软件或数据，才可以报。
            3. 如果你通过法条检索和通读，认为合同不存在上述严重的法定合规风险，请**直接输出“未发现额外风险”**，严禁为了凑字数硬编造风险。
            
            如果确实发现了严重风险，请按以下格式输出：
            ### 额外风险：XXX【高风险】
            （风险等级必须取【高风险】【中风险】【低风险】之一，按“是否会导致我方实质损失”判断）
            - **原合同条款**：...
            - **法律依据**：只能引用下方【参考法条清单】中已列出的法条，并原样保留其 [ref:xxx] 标签；清单里没有的禁止编造条文号
            - **修改建议**：...
            
            ==================== 输入数据 ====================
            【参考法条清单】
            __LAW_REF__

            【当前待审合同】
            __CONTRACT_TEXT__
            """;

        String auditPrompt = auditPromptTemplate
                .replace("__LAW_REF__", lawRefBlock)
                .replace("__CONTRACT_TEXT__", clausesText.toString());

        ChatRequest reviewReq2 = ChatRequest.builder()
                .messages(java.util.List.of(SystemMessage.from("你是资深合伙人，专门查漏补缺。"),
                        UserMessage.from(auditPrompt)))
                .build();
        ChatResponse resp2 = deepSeekModel.doChat(reviewReq2, CallType.CONTRACT_REVIEW, null);
        accumulate(tokenAcc, resp2);
        String auditRisks = resp2.aiMessage().text();

        // ==================== 组装最终结果 ====================
        progressCallback.accept("双层审查完成，正在生成最终红绿灯报告...");
        // 归一 + 去重：同一风险在 Playbook 轮和盲审轮可能被各报一次，
        // 用共享的 seenTitles 做“轮内 + 跨轮”去重，保证报告正文与风险卡片条数一致。
        Set<String> seenTitles = new HashSet<>();
        String playbookNorm = dedupeRiskBlocks(normalizeRiskBlocks(playbookRisks, "风险点"), "风险点", seenTitles);
        String auditNorm = dedupeRiskBlocks(normalizeRiskBlocks(auditRisks, "额外风险"), "额外风险", seenTitles);
        String reviewContent = formatFinalReport(playbookNorm, auditNorm);

        // ★ 结构化风险：从归一后的 Markdown 解析，作为风险清单落库并随流式结果下发
        List<RiskItem> risks = new ArrayList<>();
        risks.addAll(RiskReportParser.parse(playbookNorm, "风险点", "playbook"));
        risks.addAll(RiskReportParser.parse(auditNorm, "额外风险", "audit"));

        String baseName = filePath;
        int dotIdx = filePath.lastIndexOf('.');
        if (dotIdx > 0) baseName = filePath.substring(0, dotIdx);
        String timestamp = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        String fileName = baseName + "_审查报告_" + timestamp + ".docx";

        // 落库（内部有第三次 doChat，会继续累加到 tokenAcc）
        ContractInfo info = extractAndSaveContractInfo(filePath, contractText, fileName, tokenAcc);
        saveRiskItems(info, filePath, risks);

        // 4. 导出 Word
        restTemplate.postForObject(
                agentMcpBaseUrl + "/export", Map.of("fileName", fileName, "content", reviewContent), String.class);

        log.info("合同审查完成: file={}, tokens(in/out/total)={}/{}/{}, 风险项={}",
                filePath, tokenAcc[0], tokenAcc[1], tokenAcc[0] + tokenAcc[1], risks.size());

        return new ReviewPipelineResult(fileName, reviewContent, tokenAcc[0], tokenAcc[1], risks);
    }

    /**
     * 将两次独立审查的结果拼装成最终的稳定格式。
     *
     * <p>入参需为已 normalize 的文本（含 #### 标题与等级标记）。</p>
     */
    private String formatFinalReport(String playbookRisks, String auditRisks) {
        int playbookCount = countBlocks(playbookRisks, "#### 风险点：");
        int auditCount = countBlocks(auditRisks, "#### 额外风险：");

        StringBuilder sb = new StringBuilder();
        sb.append("## 一、审查结论\n\n");
        sb.append("经双重审查，系统为您发现 **").append(playbookCount).append("** 项 Playbook 标准偏离，以及 **")
                .append(auditCount).append("** 项合伙人盲审兜底风险。\n\n");

        sb.append("## 二、Playbook 标准偏离（律所红线）\n\n");
        if (playbookCount == 0) {
            sb.append("未发现偏离。\n\n");
        } else {
            sb.append(playbookRisks.trim()).append("\n\n");
        }

        sb.append("## 三、资深合伙人盲审兜底（额外发现）\n\n");
        if (auditCount == 0) {
            sb.append("未发现额外风险。\n\n");
        } else {
            sb.append(auditRisks.trim()).append("\n\n");
        }

        sb.append("---\n*注：以上分析仅供参考，不构成正式法律意见。*\n");
        return sb.toString();
    }

    private String normalizeRiskBlocks(String raw, String prefix) {
        if (raw == null || raw.isBlank()) return "";
        String cleaned = raw.replaceAll("(?m)^#+\\s*", "").trim();
        cleaned = cleaned.replaceAll(prefix + "\\s*\\d+\\s*：", prefix + "：");

        StringBuilder result = new StringBuilder();
        String[] lines = cleaned.split("\n");
        boolean inBlock = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith(prefix + "：")) {
                if (inBlock) result.append("\n");
                String title = trimmed;
                if (!title.contains("（HIGH）") && !title.contains("（MEDIUM）")
                        && !title.contains("（LOW）") && !title.contains("(HIGH)")
                        && !title.contains("(MEDIUM)") && !title.contains("(LOW)")
                        && !title.contains("高风险") && !title.contains("中风险") && !title.contains("低风险")) {
                    title = title + "【中风险】";
                }
                result.append("#### ").append(title).append("\n");
                inBlock = true;
            } else {
                result.append(line).append("\n");
            }
        }
        return result.toString().trim();
    }

    /**
     * 预检索法条清单：对固定查询集逐条检索并按 sourceId 去重。
     *
     * <p>检索失败（如向量库不可用）只记日志、不阻断审查；此时清单为空，
     * 模型被要求“不许编造条文号”，宁可不写依据，也不产生幻觉。</p>
     */
    private List<RetrievedClause> retrieveLawRefs() {
        Map<String, RetrievedClause> unique = new LinkedHashMap<>();
        for (String query : LAW_REF_QUERIES) {
            try {
                List<RetrievedClause> part = lawRetrievalService.searchClauses(query, LAW_REF_TOPK, LAW_REF_MIN_SCORE);
                if (part == null) continue;
                for (RetrievedClause c : part) {
                    if (c != null && c.getSourceId() != null) {
                        unique.putIfAbsent(c.getSourceId(), c);
                    }
                }
            } catch (Exception e) {
                log.warn("[合同审查] 法条预检索失败 query={} msg={}", query, e.getMessage());
            }
        }
        return new ArrayList<>(unique.values());
    }

    /** 把法条清单渲染成带 [ref:id] 的文本块；每条自带 ref，模型可逐条对应引用。 */
    private String buildLawRefBlock(List<RetrievedClause> clauses) {
        if (clauses == null || clauses.isEmpty()) {
            return "（本次未能检索到可用法条，请勿凭记忆写出任何条文号）";
        }
        StringBuilder sb = new StringBuilder();
        int i = 1;
        for (RetrievedClause c : clauses) {
            sb.append("【").append(i++).append("】")
                    .append(c.getLawName() == null ? "" : c.getLawName()).append(" ")
                    .append(c.getArticleNo() == null ? "" : c.getArticleNo());
            String status = validityLabel(c.getValidityStatus());
            if (status != null) {
                sb.append("【").append(status).append("】");
            }
            sb.append(" [ref:").append(c.getSourceId()).append("]\n");
            if (c.getContent() != null) {
                sb.append(c.getContent()).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    /** 效力状态代码转中文标签，取不到返回 null，不臆造。 */
    private String validityLabel(String code) {
        if (code == null || code.isBlank()) return null;
        return switch (code) {
            case "current" -> "现行有效";
            case "repealed" -> "已废止";
            case "pending" -> "尚未生效";
            default -> null;
        };
    }

    /**
     * 按风险标题去重：轮内重复、以及两轮之间重复的同一风险只保留一条。
     *
     * @param seenTitles 跨轮共享的已见标题集合（调用方复用同一集合即可实现跨轮去重）
     */
    private String dedupeRiskBlocks(String normalized, String prefix, Set<String> seenTitles) {
        if (normalized == null || normalized.isBlank()) return "";
        String marker = "#### " + prefix + "：";

        StringBuilder preamble = new StringBuilder();
        List<String> blocks = new ArrayList<>();
        StringBuilder cur = null;
        for (String line : normalized.split("\n")) {
            if (line.trim().startsWith(marker)) {
                if (cur != null) blocks.add(cur.toString());
                cur = new StringBuilder(line).append("\n");
            } else if (cur != null) {
                cur.append(line).append("\n");
            } else {
                preamble.append(line).append("\n");
            }
        }
        if (cur != null) blocks.add(cur.toString());

        StringBuilder out = new StringBuilder();
        String pre = preamble.toString().trim();
        if (!pre.isEmpty()) out.append(pre).append("\n");

        for (String block : blocks) {
            String firstLine = block.split("\n", 2)[0].trim();
            String title = firstLine.length() > marker.length()
                    ? firstLine.substring(marker.length()).trim() : firstLine;
            String key = normKey(stripLevel(title));
            if (key.isEmpty()) key = normKey(title);
            if (!key.isEmpty() && !seenTitles.add(key)) {
                continue; // 重复风险，丢弃
            }
            out.append(block.trim()).append("\n");
        }
        return out.toString().trim();
    }

    /** 去掉标题里的风险等级标记（【高风险】/（HIGH）等），只留风险名用于去重比较。 */
    private static String stripLevel(String title) {
        if (title == null) return "";
        return title.replaceAll("[【\\[（(]\\s*(高|中|低)风险\\s*[】\\]）)]", "")
                .replaceAll("[【\\[（(]\\s*(HIGH|MEDIUM|LOW)\\s*[】\\]）)]", "")
                .trim();
    }

    /** 去重键：去掉空白与常见标点并转小写。 */
    private static String normKey(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s【】\\[\\]（）()，。、：:；;！!？?—\\-]", "").toLowerCase();
    }

    private int countBlocks(String text, String prefix) {
        if (text == null || text.isBlank()) return 0;
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(prefix, idx)) >= 0) {
            count++;
            idx += prefix.length();
        }
        return count;
    }

    /**
     * 提取合同要素并存入 MySQL。
     *
     * <p>tokenAcc 是流水线共享的累加器，这里第三次大模型调用（要素提取）也会往里累加，
     * 保证落库的 token 覆盖三轮调用。</p>
     *
     * @return 落库后的 ContractInfo（含自增 id，供风险项关联）；失败返回 null
     */
    private ContractInfo extractAndSaveContractInfo(String filePath, String contractText, String reportFileName, int[] tokenAcc) {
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

            ChatResponse resp = deepSeekModel.doChat(request, CallType.CONTRACT_REVIEW, null);
            // ★ 要素提取这轮也累加到 tokenAcc
            accumulate(tokenAcc, resp);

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

            // ★ token 落库（包含三轮调用）
            info.setPromptTokens(tokenAcc[0]);
            info.setCompletionTokens(tokenAcc[1]);
            info.setTotalTokens(tokenAcc[0] + tokenAcc[1]);

            info.setReportFileName(reportFileName);

            ContractInfo saved = contractInfoRepository.save(info);
            log.info("成功提取并保存合同要素：甲方={}, 金额={}, tokens(in/out/total)={}/{}/{}",
                    saved.getPartyA(), saved.getContractAmount(),
                    saved.getPromptTokens(), saved.getCompletionTokens(), saved.getTotalTokens());
            return saved;
        } catch (Exception e) {
            log.error("提取合同要素失败，不影响主流程", e);
            return null;
        }
    }

    /**
     * 结构化风险落库：关联到本次审查记录，供台账回看与前端定位。
     *
     * <p>落库失败只记日志，不影响审查主流程。</p>
     */
    private void saveRiskItems(ContractInfo info, String filePath, List<RiskItem> risks) {
        if (info == null || info.getId() == null || risks == null || risks.isEmpty()) {
            return;
        }
        try {
            riskItemRepository.deleteByContractId(info.getId());
            java.time.LocalDateTime now = java.time.LocalDateTime.now();
            for (RiskItem r : risks) {
                r.setContractId(info.getId());
                r.setFilePath(filePath);
                r.setCreateTime(now);
            }
            riskItemRepository.saveAll(risks);
            log.info("结构化风险落库完成: contractId={}, count={}", info.getId(), risks.size());
        } catch (Exception e) {
            log.error("结构化风险落库失败，不影响主流程", e);
        }
    }

    /** 从 ChatResponse 里读 token，缺失返回 0 */
    private int[] readUsage(ChatResponse response) {
        try {
            var tu = response.metadata().tokenUsage();
            if (tu == null) return new int[]{0, 0};
            int in = tu.inputTokenCount() != null ? tu.inputTokenCount() : 0;
            int out = tu.outputTokenCount() != null ? tu.outputTokenCount() : 0;
            return new int[]{in, out};
        } catch (Exception e) {
            return new int[]{0, 0};
        }
    }

    /** 累加：把一个 ChatResponse 的 token 塞进累加器 */
    private void accumulate(int[] acc, ChatResponse response) {
        int[] cur = readUsage(response);
        acc[0] += cur[0];
        acc[1] += cur[1];
    }

    /**
     * 流水线结果：一次性把文件名、正文、token、结构化风险四个信息带回来。
     */
    private static class ReviewPipelineResult {
        final String fileName;
        final String content;
        final int promptTokens;
        final int completionTokens;
        final List<RiskItem> risks;

        ReviewPipelineResult(String fileName, String content, int promptTokens, int completionTokens, List<RiskItem> risks) {
            this.fileName = fileName;
            this.content = content;
            this.promptTokens = promptTokens;
            this.completionTokens = completionTokens;
            this.risks = risks;
        }
    }
}
