package com.zlh.aiagent.service.law;

import com.zlh.aiagent.utils.TraceHeaderInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Service;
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
