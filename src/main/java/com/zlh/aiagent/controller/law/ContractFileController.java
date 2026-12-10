package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.jpa.law.ContractInfoRepository;
import com.zlh.aiagent.service.law.ContractReviewAgentService;
import com.zlh.aiagent.utils.TenantContext;
import com.zlh.aiagent.utils.TraceHeaderInterceptor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.Set;

@Slf4j
@RestController
@RequestMapping("/api/contract")
public class ContractFileController {

    @Autowired
    private ContractReviewAgentService contractReviewAgentService;

    @Autowired
    private ContractInfoRepository contractInfoRepository;

    private final RestTemplate restTemplate = buildRestTemplate();

    /** agentmcp 服务地址，取配置；默认本地 8082。 */
    @Value("${agent.contract.base-url:http://localhost:8082}")
    private String agentMcpBaseUrl;

    /** SSE 审查超时；单次审查约 200s，留足余量避免连接被提前掐断。 */
    @Value("${agent.contract.review-timeout-ms:600000}")
    private long reviewTimeoutMs;

    private static RestTemplate buildRestTemplate() {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3_000);
        // 上传/下载/读全文都可能传大文件，读超时放宽到 60s
        factory.setReadTimeout(60_000);
        RestTemplate rt = new RestTemplate(factory);
        // 双服务联调：每次出站调用带上当前 traceId，agentmcp 侧日志可归到同一条链路
        rt.getInterceptors().add(new TraceHeaderInterceptor());
        return rt;
    }

    /** 允许上传的扩展名 */
    private static final Set<String> ALLOWED_EXTS = Set.of(".docx", ".pdf", ".txt");
    /** 单文件大小上限：20MB */
    private static final long MAX_FILE_SIZE = 20L * 1024 * 1024;

    /**
     * 上传合同：前端 → allagent → agentmcp 落盘。
     *
     * <p>真正的“原始名 + 时间戳”命名在 agentmcp 的 DocumentToolService.saveUploadedFile 里，
     * 这里只负责校验和透传。</p>
     */
    @PostMapping("/upload")
    public Map<String, Object> upload(@RequestParam("file") MultipartFile file) {
        // 1. 空文件校验
        if (file == null || file.isEmpty()) {
            return Map.of("success", false, "message", "文件为空");
        }

        // 2. 文件名与扩展名校验
        String originalName = file.getOriginalFilename();
        if (originalName == null || originalName.isBlank()) {
            return Map.of("success", false, "message", "文件名缺失");
        }
        String lower = originalName.toLowerCase();
        boolean extOk = ALLOWED_EXTS.stream().anyMatch(lower::endsWith);
        if (!extOk) {
            return Map.of("success", false, "message", "仅支持 .docx / .pdf / .txt");
        }

        // 3. 文件大小校验（前端虽然也有，但后端必须兜底）
        if (file.getSize() > MAX_FILE_SIZE) {
            return Map.of("success", false, "message", "文件不能超过 20MB");
        }

        try {
            MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
            body.add("file", new ByteArrayResource(file.getBytes()) {
                @Override
                public String getFilename() {
                    return originalName;
                }
            });
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.MULTIPART_FORM_DATA);
            HttpEntity<MultiValueMap<String, Object>> req = new HttpEntity<>(body, headers);

            ResponseEntity<Map> resp = restTemplate.postForEntity(
                    agentMcpBaseUrl + "/api/contract/upload", req, Map.class);
            Map result = resp.getBody();
            if (result == null) {
                return Map.of("success", false, "message", "上传返回为空");
            }
            log.info("合同上传成功: original={}, stored={}", originalName, result.get("filePath"));
            return result;
        } catch (Exception e) {
            log.error("上传合同失败", e);
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    /**
     * 下载审查报告：前端 → allagent → agentmcp 读文件流。
     *
     * <p>fileName 是 agentmcp 生成的报告文件名（如 xxx_审查报告_20261201150000.docx），
     * 这里原样透传给 agentmcp 的 /api/contract/download。</p>
     */
    @GetMapping("/download")
    public ResponseEntity<byte[]> download(@RequestParam String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        if (!contractInfoRepository.existsByReportFileNameAndTenantId(fileName, TenantContext.current())) {
            return ResponseEntity.notFound().build();
        }
        try {
            // {fileName} 占位符替换，比 {1} 更直观
            ResponseEntity<byte[]> resp = restTemplate.getForEntity(
                    agentMcpBaseUrl + "/api/contract/download?fileName={fileName}",
                    byte[].class, fileName);
            if (resp.getStatusCode() != HttpStatus.OK || resp.getBody() == null) {
                return ResponseEntity.notFound().build();
            }

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
            // 关键：中文文件名必须用 RFC 5987 的 filename*，否则浏览器下载会乱码
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(fileName, java.nio.charset.StandardCharsets.UTF_8)
                    .build());
            return new ResponseEntity<>(resp.getBody(), headers, HttpStatus.OK);
        } catch (Exception e) {
            log.error("下载报告失败: {}", fileName, e);
            return ResponseEntity.notFound().build();
        }
    }

    /**
     * 读取合同全文：供前端渲染原文，并在点风险项时定位、高亮命中片段。
     *
     * <p>透传 agentmcp 的 /api/contract/read；filePath 为 /upload 返回的 storedName。</p>
     */
    @GetMapping("/text")
    public Map<String, Object> text(@RequestParam String filePath) {
        if (filePath == null || filePath.isBlank()) {
            return Map.of("success", false, "message", "filePath 不能为空");
        }
        // 只允许读取本租户已审查合同的原文，防止凭 storedName 跨租户读取
        if (!contractInfoRepository.existsByFilePathAndTenantId(filePath, TenantContext.current())) {
            return Map.of("success", false, "message", "合同不存在");
        }
        try {
            String content = restTemplate.postForObject(
                    agentMcpBaseUrl + "/api/contract/read",
                    Map.of("relativePath", filePath), String.class);
            if (content == null || content.startsWith("文件不存在")) {
                return Map.of("success", false, "message", "读取合同失败");
            }
            return Map.of("success", true, "filePath", filePath, "content", content);
        } catch (Exception e) {
            log.error("读取合同全文失败: {}", filePath, e);
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    /**
     * SSE 流式审查。
     *
     * <p>filePath 是 /upload 返回的 storedName（原始名 + 时间戳），
     * 直接传给 ContractReviewAgentService，由它内部拼报告名并落库。</p>
     */
    @GetMapping(value = "/review-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter reviewStream(@RequestParam String filePath,
                                   @RequestParam(required = false) Long profileId,
                                   @RequestParam(required = false) Long caseId) {
        if (filePath == null || filePath.isBlank()) {
            SseEmitter emitter = new SseEmitter(0L);
            try {
                emitter.send(SseEmitter.event().name("error").data("filePath 不能为空"));
                emitter.complete();
            } catch (Exception ignore) {}
            return emitter;
        }
        SseEmitter emitter = new SseEmitter(reviewTimeoutMs);
        // 异步线程拿不到 ThreadLocal，租户在请求线程取好后显式传入
        contractReviewAgentService.reviewContractWithStream(
                filePath, profileId, caseId, TenantContext.current(), emitter);
        return emitter;
    }
}