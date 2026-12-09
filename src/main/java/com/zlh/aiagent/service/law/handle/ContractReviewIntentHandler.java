package com.zlh.aiagent.service.law.handle;

import com.zlh.aiagent.data.common.CommonIntentResult;
import com.zlh.aiagent.instances.IIntentHandler;
import com.zlh.aiagent.model.DeepSeekModel;
import com.zlh.aiagent.service.law.ContractReviewAgentService;
import com.zlh.aiagent.utils.TraceHeaderInterceptor;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Component
@Order(1)
@ConditionalOnProperty(name = "agent.domain.name", havingValue = "law")
public class ContractReviewIntentHandler implements IIntentHandler {

    @Autowired
    private ContractReviewAgentService contractReviewAgentService;

    @Autowired
    private DeepSeekModel deepSeekModel;

    /** agentmcp 服务地址，取配置；默认本地 8082。 */
    @Value("${agent.contract.base-url:http://localhost:8082}")
    private String agentMcpBaseUrl;

    /** 访问 agentmcp 的 HTTP 客户端，带超时，避免 8082 异常时无限阻塞。 */
    private final RestTemplate restTemplate = buildRestTemplate();

    private static RestTemplate buildRestTemplate() {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3_000);
        factory.setReadTimeout(30_000);
        RestTemplate rt = new RestTemplate(factory);
        // 双服务联调：列合同文件的调用也带上 traceId，出问题时两边日志能对齐
        rt.getInterceptors().add(new TraceHeaderInterceptor());
        return rt;
    }

    /**
     * 会话级待选文件状态：sessionId -> 上一轮列出的文件列表。
     * 用户回复“第 X 个”时，从这里取对应文件。
     *
     * <p>用 Caffeine 注入 30 分钟过期 + 容量上限，避免用户不再选择时状态永久驻留内存。</p>
     */
    private final Cache<String, List<String>> pendingFilesCache = Caffeine.newBuilder()
            .maximumSize(1_000)
            .expireAfterWrite(Duration.ofMinutes(30))
            .build();

    @Override
    public String getName() {
        return "contract-review";
    }

    /**
     * 只判断“是不是合同审查意图”。“第 X 个”这种上下文相关的判断放到 handle 里做，
     * 因为 matches 拿不到 sessionId。
     */
    @Override
    public boolean matches(String message) {
        if (message == null) return false;
        return isContractReviewIntent(message);
    }

    @Override
    public CommonIntentResult handle(String sessionId, String message, Map<String, Object> context) {
        // 0. 优先处理“第 X 个”：从会话待选文件里取
        String fromPending = resolveFromPendingFiles(sessionId, message);
        if (fromPending != null) {
            log.info("从待选文件解析出: sessionId={}, file={}", sessionId, fromPending);
            return doReview(sessionId, fromPending);
        }

        // 1. 从用户消息里提取文件路径
        String filePath = extractContractFilePath(message);

        // 2. 提取不到 → 列出文件让用户选
        if (filePath == null) {
            List<String> files = listContractFiles();
            if (files == null || files.isEmpty()) {
                return CommonIntentResult.reply("当前没有可审查的合同文件，请先上传合同。");
            }
            savePendingFiles(sessionId, files);

            StringBuilder sb = new StringBuilder("检测到您想审查合同，但未指定具体文件。当前可审查的合同有：\n");
            for (int i = 0; i < files.size(); i++) {
                sb.append(i + 1).append(". ").append(files.get(i)).append("\n");
            }
            sb.append("\n请回复文件名，或直接说“第 X 个”。");
            return CommonIntentResult.reply(sb.toString());
        }

        // 3. 走合同审查
        return doReview(sessionId, filePath);
    }

    // ==================== 审查执行 ====================

    private CommonIntentResult doReview(String sessionId, String filePath) {
        try {
            String result = contractReviewAgentService.reviewContract(filePath);
            clearPendingFiles(sessionId);
            return CommonIntentResult.reply(result);
        } catch (Exception e) {
            log.error("合同审查失败: filePath={}", filePath, e);
            return CommonIntentResult.skip();
        }
    }

    // ==================== 意图识别 ====================

    private boolean isContractReviewIntent(String message) {
        String lower = message.toLowerCase();
        // 只认明确的审查类动词；去掉“看看/检查”等宽泛词，
        // 避免把“看看合同相关的法律知识”这类咨询误判为合同审查
        boolean hasReviewWord = lower.contains("审查") || lower.contains("审核")
                || lower.contains("审阅") || lower.contains("审一下") || lower.contains("检查一下");
        if (!hasReviewWord) return false;
        boolean hasContractWord = lower.contains("合同") || lower.contains("协议") || lower.contains("条款");
        boolean hasFileWord = lower.contains(".docx") || lower.contains(".pdf") || lower.contains(".txt");
        return hasContractWord || hasFileWord;
    }

    // ==================== 文件路径提取 ====================

    /**
     * 从用户消息里提取文件路径。
     * 优先正则提取带后缀的完整文件名；没有后缀时，用大模型在文件列表里做语义匹配。
     */
    private String extractContractFilePath(String message) {
        if (message == null) return null;

        // 1. 正则提取带后缀的完整文件名
        Pattern p = Pattern.compile("([\\w\\-./:\\\\\\u4e00-\\u9fa5]+\\.(docx|pdf|txt))");
        Matcher m = p.matcher(message);
        if (m.find()) {
            return m.group(1);
        }

        // 2. 没有完整文件名时，用大模型做语义匹配
        List<String> files = listContractFiles();
        if (files == null || files.isEmpty()) {
            return null;
        }
        try {
            String prompt = String.format("""
                用户想审查合同，但没指定具体文件名。
                用户说：“%s”
                当前可选的合同文件：
                %s
                请判断用户最可能指的是哪个文件。如果无法确定，输出 NONE。
                只输出文件名或 NONE，不要输出其他内容。
                """, message, String.join("\n", files));

            String matched = deepSeekModel.doChat(
                    dev.langchain4j.model.chat.request.ChatRequest.builder()
                            .messages(java.util.List.of(
                                    dev.langchain4j.data.message.SystemMessage.from("你是一个精准的文件名匹配器。"),
                                    dev.langchain4j.data.message.UserMessage.from(prompt)
                            ))
                            .build()
            ).aiMessage().text().trim();

            if (!"NONE".equalsIgnoreCase(matched) && files.contains(matched)) {
                log.info("语义匹配到文件: {}", matched);
                return matched;
            }
        } catch (Exception e) {
            log.warn("语义匹配文件名失败: {}", e.getMessage());
        }
        return null;
    }

    // ==================== 会话级待选文件状态 ====================

    private void savePendingFiles(String sessionId, List<String> files) {
        if (files != null && !files.isEmpty()) {
            pendingFilesCache.put(sessionId, files);
        }
    }

    private String resolveFromPendingFiles(String sessionId, String message) {
        List<String> files = pendingFilesCache.getIfPresent(sessionId);
        if (files == null || files.isEmpty()) return null;
        Matcher m = Pattern.compile("第\\s*(\\d+)\\s*个").matcher(message);
        if (!m.find()) return null;
        int index;
        try {
            index = Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
        if (index < 1 || index > files.size()) return null;
        return files.get(index - 1);
    }

    private void clearPendingFiles(String sessionId) {
        pendingFilesCache.invalidate(sessionId);
    }

    // ==================== 调 agentmcp 列文件 ====================

    private List<String> listContractFiles() {
        try {
            String url = agentMcpBaseUrl + "/api/contract/list";
            ParameterizedTypeReference<List<String>> typeRef = new ParameterizedTypeReference<>() {};
            ResponseEntity<List<String>> resp = restTemplate.exchange(
                    url,
                    HttpMethod.POST,
                    HttpEntity.EMPTY,
                    typeRef
            );
            return resp.getBody();
        } catch (Exception e) {
            log.warn("列出合同文件失败: {}", e.getMessage());
            return null;
        }
    }
}