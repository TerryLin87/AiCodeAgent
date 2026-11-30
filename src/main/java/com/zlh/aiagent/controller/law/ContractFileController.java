package com.zlh.aiagent.controller.law;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/contract")
public class ContractFileController {

    private final RestTemplate restTemplate = new RestTemplate();
    private final String agentMcpBaseUrl = "http://localhost:8082";

    /**
     * 上传合同：前端 → allagent → agentmcp 落盘。
     */
    @PostMapping("/upload")
    public Map<String, Object> upload(@RequestParam("file") MultipartFile file) {
        try {
            MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
            body.add("file", new ByteArrayResource(file.getBytes()) {
                @Override
                public String getFilename() {
                    return file.getOriginalFilename();
                }
            });
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.MULTIPART_FORM_DATA);
            HttpEntity<MultiValueMap<String, Object>> req = new HttpEntity<>(body, headers);

            ResponseEntity<Map> resp = restTemplate.postForEntity(
                    agentMcpBaseUrl + "/api/contract/upload", req, Map.class);
            return resp.getBody() == null ? Map.of("success", false, "message", "上传返回为空") : resp.getBody();
        } catch (Exception e) {
            log.error("上传合同失败", e);
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    /**
     * 下载审查报告：前端 → allagent → agentmcp 读文件流。
     */
    @GetMapping("/download")
    public ResponseEntity<byte[]> download(@RequestParam String fileName) {
        try {
            ResponseEntity<byte[]> resp = restTemplate.getForEntity(
                    agentMcpBaseUrl + "/api/contract/download?fileName={1}", byte[].class, fileName);
            if (resp.getStatusCode() != HttpStatus.OK || resp.getBody() == null) {
                return ResponseEntity.notFound().build();
            }
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(fileName, java.nio.charset.StandardCharsets.UTF_8).build());
            return new ResponseEntity<>(resp.getBody(), headers, HttpStatus.OK);
        } catch (Exception e) {
            log.error("下载报告失败: {}", fileName, e);
            return ResponseEntity.notFound().build();
        }
    }
}