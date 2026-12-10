package com.zlh.aiagent.service.law;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.zlh.aiagent.data.entity.law.ContractElement;
import com.zlh.aiagent.data.entity.law.ContractInfo;
import com.zlh.aiagent.enums.CallType;
import com.zlh.aiagent.jpa.law.ContractElementRepository;
import com.zlh.aiagent.jpa.law.ContractInfoRepository;
import com.zlh.aiagent.model.DeepSeekModel;
import com.zlh.aiagent.utils.TenantContext;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 合同要素抽取：优先 LLM 结构化输出，缺失项用规则兜底；每条带原文片段与字符位置。
 */
@Slf4j
@Service
public class ContractElementService {

    private static final int MAX_TEXT_FOR_LLM = 30_000;
    private static final int MAX_ELEMENTS = 40;
    private static final Set<String> TYPES = Set.of(
            "PARTY_A", "PARTY_B", "AMOUNT", "TERM", "PAYMENT_NODE", "PENALTY",
            "JURISDICTION", "EFFECTIVE_DATE", "TERMINATION", "OTHER");

    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("PARTY_A", "甲方"),
            Map.entry("PARTY_B", "乙方"),
            Map.entry("AMOUNT", "合同金额"),
            Map.entry("TERM", "合同期限"),
            Map.entry("PAYMENT_NODE", "付款节点"),
            Map.entry("PENALTY", "违约金"),
            Map.entry("JURISDICTION", "争议管辖"),
            Map.entry("EFFECTIVE_DATE", "生效日期"),
            Map.entry("TERMINATION", "解除/终止"),
            Map.entry("OTHER", "其他要素")
    );

    private static final Pattern AMOUNT_PATTERN = Pattern.compile(
            "(?:人民币\\s*)?([0-9０-９][0-9０-９,，.．]*\\s*(?:万元|亿元|万|亿|元)|人民币[零壹贰叁肆伍陆柒捌玖拾佰仟万亿圆元角分整]{2,})");
    private static final Pattern PENALTY_PATTERN = Pattern.compile(
            "(万分之[零一二三四五六七八九十0-9]+|千分之[零一二三四五六七八九十0-9]+|[0-9０-９.．]+\\s*(?:%|％|‰))");
    private static final Pattern DATE_PATTERN = Pattern.compile(
            "(\\d{4}\\s*[年./-]\\s*\\d{1,2}\\s*[月./-]\\s*\\d{1,2}\\s*日?|\\d{4}\\s*年\\s*\\d{1,2}\\s*月)");

    @Autowired
    private ContractInfoRepository contractInfoRepository;

    @Autowired
    private ContractElementRepository elementRepository;

    @Autowired
    private ContractDocumentClient documentClient;

    @Autowired
    private DeepSeekModel deepSeekModel;

    public List<ContractElement> list(Long contractId) {
        return elementRepository.findByContractIdOrderByIdAsc(contractId);
    }

    @Transactional
    public List<ContractElement> extract(Long contractId) {
        ContractInfo info = contractInfoRepository.findByIdAndTenantId(contractId, TenantContext.current())
                .orElseThrow(() -> new IllegalArgumentException("审查记录不存在: " + contractId));
        String text = documentClient.readText(info.getFilePath());

        List<ElementCandidate> candidates = new ArrayList<>();
        LlmResult llmResult = extractByLlm(text);
        if (llmResult != null) {
            candidates.addAll(llmResult.candidates);
            addTokens(info, llmResult.promptTokens, llmResult.completionTokens);
        }
        candidates.addAll(extractByRules(text, info));

        List<ContractElement> elements = buildElements(contractId, info.getFilePath(), text, candidates);
        elementRepository.deleteByContractId(contractId);
        elementRepository.saveAll(elements);
        log.info("[合同要素] contractId={}, elements={}, llm={}", contractId, elements.size(), llmResult != null);
        return elements;
    }

    private LlmResult extractByLlm(String text) {
        try {
            String sample = text.length() > MAX_TEXT_FOR_LLM ? text.substring(0, MAX_TEXT_FOR_LLM) : text;
            String prompt = """
                    你是合同要素抽取器。请从合同文本中抽取结构化要素，只输出严格 JSON，不要输出解释或 Markdown 标记。
                    输出格式：
                    {"elements":[{"type":"AMOUNT","label":"合同金额","value":"人民币100万元","sourceText":"合同总金额为人民币100万元","confidence":0.9}]}
                    类型枚举：PARTY_A, PARTY_B, AMOUNT, TERM, PAYMENT_NODE, PENALTY, JURISDICTION, EFFECTIVE_DATE, TERMINATION, OTHER。
                    要求：
                    1. sourceText 必须逐字摘自合同原文，不得改写；
                    2. 同一个付款节点/日期可以多条，找不到的要素不要输出；
                    3. 最多 30 条；
                    4. value 保留原文表述（金额、日期不要换算）。

                    【合同文本】
                    __CONTRACT_TEXT__
                    """;
            String fullPrompt = prompt.replace("__CONTRACT_TEXT__", sample);
            ChatRequest request = ChatRequest.builder()
                    .messages(List.<ChatMessage>of(
                            SystemMessage.from("你是精准的合同要素抽取器，只输出严格 JSON。"),
                            UserMessage.from(fullPrompt)))
                    .build();
            ChatResponse resp = deepSeekModel.doChat(request, CallType.CONTRACT_REVIEW, null);
            String raw = resp.aiMessage().text();
            String jsonStr = raw.replaceAll("(?s)```(?:json)?\\s*(.*?)\\s*```", "$1").trim();
            JSONObject json = JSON.parseObject(jsonStr);
            JSONArray array = json == null ? null : json.getJSONArray("elements");
            List<ElementCandidate> list = new ArrayList<>();
            if (array != null) {
                for (int i = 0; i < array.size(); i++) {
                    JSONObject item = array.getJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    String type = normalizeType(item.getString("type"));
                    String value = trimToNull(item.getString("value"));
                    if (type == null || value == null) {
                        continue;
                    }
                    String label = trimToNull(item.getString("label"));
                    Double confidence = item.getDouble("confidence");
                    list.add(new ElementCandidate(type,
                            label == null ? LABELS.getOrDefault(type, type) : label,
                            value,
                            trimToNull(item.getString("sourceText")),
                            confidence == null ? 0.8 : clamp(confidence),
                            "LLM"));
                }
            }
            int[] usage = readUsage(resp);
            return new LlmResult(list, usage[0], usage[1]);
        } catch (Exception e) {
            log.warn("[合同要素] LLM 抽取失败，使用规则兜底: {}", e.getMessage());
            return null;
        }
    }

    private List<ElementCandidate> extractByRules(String text, ContractInfo info) {
        List<ElementCandidate> list = new ArrayList<>();
        if (info.getPartyA() != null && !info.getPartyA().isBlank() && !"未约定".equals(info.getPartyA())) {
            list.add(new ElementCandidate("PARTY_A", "甲方", info.getPartyA(), null, 0.95, "RULE"));
        }
        if (info.getPartyB() != null && !info.getPartyB().isBlank() && !"未约定".equals(info.getPartyB())) {
            list.add(new ElementCandidate("PARTY_B", "乙方", info.getPartyB(), null, 0.95, "RULE"));
        }

        List<String> sentences = splitSentences(text);
        int paymentCount = 0;
        int termCount = 0;
        int terminationCount = 0;
        int jurisdictionCount = 0;

        for (String sentence : sentences) {
            if (sentence.contains("金额") || sentence.contains("总价") || sentence.contains("价款")) {
                Matcher m = AMOUNT_PATTERN.matcher(sentence);
                if (m.find()) {
                    list.add(new ElementCandidate("AMOUNT", "合同金额", m.group(1).trim(),
                            sentence, 0.72, "RULE"));
                }
            }
            if (sentence.contains("违约金") || sentence.contains("逾期")) {
                Matcher m = PENALTY_PATTERN.matcher(sentence);
                if (m.find()) {
                    list.add(new ElementCandidate("PENALTY", "违约金", m.group(1).trim(),
                            sentence, 0.72, "RULE"));
                }
            }
            if (sentence.contains("生效") || sentence.contains("签订") || sentence.contains("签署")) {
                Matcher m = DATE_PATTERN.matcher(sentence);
                if (m.find()) {
                    list.add(new ElementCandidate("EFFECTIVE_DATE", "生效日期", m.group(1).trim(),
                            sentence, 0.7, "RULE"));
                }
            }
            if (paymentCount < 6 && (sentence.contains("付款") || sentence.contains("支付")
                    || sentence.contains("结算") || sentence.contains("首付") || sentence.contains("尾款")
                    || sentence.contains("进度款"))) {
                list.add(new ElementCandidate("PAYMENT_NODE", "付款节点",
                        cap(sentence, 200), sentence, 0.62, "RULE"));
                paymentCount++;
            }
            if (termCount < 3 && (sentence.contains("合同期限") || sentence.contains("有效期")
                    || sentence.contains("服务期") || sentence.contains("合作期")
                    || sentence.contains("履行期限"))) {
                list.add(new ElementCandidate("TERM", "合同期限",
                        cap(sentence, 200), sentence, 0.62, "RULE"));
                termCount++;
            }
            if (terminationCount < 3 && (sentence.contains("解除") || sentence.contains("终止"))) {
                list.add(new ElementCandidate("TERMINATION", "解除/终止",
                        cap(sentence, 200), sentence, 0.6, "RULE"));
                terminationCount++;
            }
            if (jurisdictionCount < 2 && (sentence.contains("管辖") || sentence.contains("仲裁")
                    || sentence.contains("人民法院"))) {
                list.add(new ElementCandidate("JURISDICTION", "争议管辖",
                        cap(sentence, 200), sentence, 0.66, "RULE"));
                jurisdictionCount++;
            }
        }
        return list;
    }

    private List<ContractElement> buildElements(Long contractId, String filePath, String text,
                                                List<ElementCandidate> candidates) {
        Map<String, ElementCandidate> unique = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        for (ElementCandidate c : candidates) {
            if (c.type == null || c.value == null || c.value.isBlank()) {
                continue;
            }
            // 过滤合同模板里的下划线/横线占位符，避免把空白栏位当成要素
            if (c.value.matches("[_\\-—\\s]+")) {
                continue;
            }
            String key = c.type + "|" + normalizeValue(c.value);
            if (!seen.add(key)) {
                continue;
            }
            ElementCandidate exists = unique.get(key);
            // LLM 结果优先于规则结果
            if (exists == null || (!"LLM".equals(exists.extractor) && "LLM".equals(c.extractor))) {
                unique.put(key, c);
            }
        }

        List<ContractElement> elements = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        for (ElementCandidate c : unique.values()) {
            if (elements.size() >= MAX_ELEMENTS) {
                break;
            }
            ContractElement element = new ContractElement();
            element.setContractId(contractId);
            element.setFilePath(filePath);
            element.setElementType(c.type);
            element.setLabel(c.label == null ? LABELS.getOrDefault(c.type, c.type) : c.label);
            element.setValue(cap(c.value, 500));
            element.setSourceText(c.sourceText == null ? null : cap(c.sourceText, 500));
            element.setConfidence(round(c.confidence));
            element.setExtractor(c.extractor);
            element.setCreatedAt(now);
            locate(text, element, c);
            elements.add(element);
        }
        return elements;
    }

    private void locate(String text, ContractElement element, ElementCandidate candidate) {
        String needle = candidate.sourceText;
        int idx = needle == null ? -1 : text.indexOf(needle);
        if (idx < 0 && candidate.value != null) {
            idx = text.indexOf(candidate.value);
            if (idx >= 0 && element.getSourceText() == null) {
                element.setSourceText(cap(candidate.value, 500));
            }
        }
        if (idx >= 0) {
            element.setCharStart(idx);
            element.setCharEnd(idx + (needle == null || needle.isEmpty() ? candidate.value.length() : needle.length()));
        }
    }

    private void addTokens(ContractInfo info, int prompt, int completion) {
        if (prompt <= 0 && completion <= 0) {
            return;
        }
        int p = info.getPromptTokens() == null ? 0 : info.getPromptTokens();
        int c = info.getCompletionTokens() == null ? 0 : info.getCompletionTokens();
        info.setPromptTokens(p + prompt);
        info.setCompletionTokens(c + completion);
        info.setTotalTokens(p + prompt + c + completion);
        contractInfoRepository.save(info);
    }

    private static List<String> splitSentences(String text) {
        List<String> list = new ArrayList<>();
        for (String line : text.replace("\r", "").split("\n+")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.length() > 200) {
                for (String s : trimmed.split("(?<=[。；;！？!?])")) {
                    if (!s.isBlank()) {
                        list.add(s.trim());
                    }
                }
            } else {
                list.add(trimmed);
            }
        }
        if (list.size() < 5) {
            list.clear();
            for (String s : text.split("(?<=[。；;！？!?\\n])")) {
                if (!s.isBlank()) {
                    list.add(s.trim());
                }
            }
        }
        return list;
    }

    private static int[] readUsage(ChatResponse response) {
        try {
            var usage = response.metadata().tokenUsage();
            if (usage == null) {
                return new int[]{0, 0};
            }
            return new int[]{
                    usage.inputTokenCount() == null ? 0 : usage.inputTokenCount(),
                    usage.outputTokenCount() == null ? 0 : usage.outputTokenCount()
            };
        } catch (Exception e) {
            return new int[]{0, 0};
        }
    }

    private static String normalizeType(String type) {
        if (type == null || type.isBlank()) {
            return null;
        }
        String t = type.trim().toUpperCase(Locale.ROOT);
        return TYPES.contains(t) ? t : "OTHER";
    }

    private static String normalizeValue(String value) {
        return value == null ? "" : value.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private static String cap(String s, int max) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) + "…" : t;
    }

    private static double clamp(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    private static String trimToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static final class ElementCandidate {
        private final String type;
        private final String label;
        private final String value;
        private final String sourceText;
        private final double confidence;
        private final String extractor;

        private ElementCandidate(String type, String label, String value, String sourceText,
                                 double confidence, String extractor) {
            this.type = type;
            this.label = label;
            this.value = value;
            this.sourceText = sourceText;
            this.confidence = confidence;
            this.extractor = extractor;
        }
    }

    private static final class LlmResult {
        private final List<ElementCandidate> candidates;
        private final int promptTokens;
        private final int completionTokens;

        private LlmResult(List<ElementCandidate> candidates, int promptTokens, int completionTokens) {
            this.candidates = candidates;
            this.promptTokens = promptTokens;
            this.completionTokens = completionTokens;
        }
    }
}
