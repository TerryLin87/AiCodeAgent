package com.zlh.aiagent.service.law;

import com.zlh.aiagent.utils.TraceHeaderInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestTemplate;

import java.util.Map;

/**
 * agentmcp（文档手脚服务）的统一客户端：读全文、导出 Word。
 */
@Service
public class ContractDocumentClient {

    @Value("${agent.contract.base-url:http://localhost:8082}")
    private String baseUrl;

    private final RestTemplate restTemplate = buildRestTemplate();

    private static RestTemplate buildRestTemplate() {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3_000);
        factory.setReadTimeout(60_000);
        RestTemplate rt = new RestTemplate(factory);
        rt.getInterceptors().add(new TraceHeaderInterceptor());
        return rt;
    }

    public String readText(String filePath) {
        String text = restTemplate.postForObject(
                baseUrl + "/api/contract/read", Map.of("relativePath", filePath), String.class);
        if (text == null || text.startsWith("文件不存在") || text.startsWith("解析失败")) {
            throw new RuntimeException("读取合同失败");
        }
        return text;
    }

    public String upload(byte[] bytes, String originalName) {
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("file", new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return originalName;
            }
        });
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        ResponseEntity<Map> resp = restTemplate.postForEntity(
                baseUrl + "/api/contract/upload", new HttpEntity<>(body, headers), Map.class);
        Map<?, ?> result = resp.getBody();
        if (result == null || !Boolean.TRUE.equals(result.get("success"))) {
            throw new RuntimeException(result == null ? "上传返回为空" : String.valueOf(result.get("message")));
        }
        Object filePath = result.get("filePath");
        if (filePath == null) {
            throw new RuntimeException("上传返回缺少 filePath");
        }
        return filePath.toString();
    }

    public byte[] downloadBytes(String fileName) {
        ResponseEntity<byte[]> resp = restTemplate.getForEntity(
                baseUrl + "/api/contract/download?fileName={fileName}", byte[].class, fileName);
        if (resp.getStatusCode().isError() || resp.getBody() == null) {
            throw new RuntimeException("下载文件失败: " + fileName);
        }
        return resp.getBody();
    }

    public String exportWord(String fileName, String content) {
        String result = restTemplate.exchange(
                baseUrl + "/api/contract/export",
                HttpMethod.POST,
                new HttpEntity<>(Map.of("fileName", fileName, "content", content)),
                String.class
        ).getBody();
        if (result == null || result.startsWith("导出失败") || result.startsWith("文件名非法")) {
            throw new RuntimeException("导出 Word 失败: " + result);
        }
        return fileName;
    }
}
