package com.zlh.aiagent.service.law.source;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.time.Duration;

/**
 * 法务第三方数据源共用的 HTTP 助手：POST JSON、鉴权头、错误归一化、字段容错取值。
 *
 * <p>外部平台尚未稳定对接时，字段名可能随文档调整；本类提供“多候选字段名”的容错取值，
 * 避免因某个字段缺失而整体解析失败。</p>
 */
final class LawHttpSupport {

    private LawHttpSupport() {
    }

    static final MediaType JSON_TYPE = MediaType.parse("application/json; charset=utf-8");

    /**
     * POST 一个 JSON 请求体，返回解析后的 JSON 对象；非 2xx 抛出异常由聚合器容错。
     */
    static JSONObject postJson(OkHttpClient client, String url, JSONObject payload,
                               String headerName, String headerValue, long timeoutMs) throws Exception {
        Request.Builder rb = new Request.Builder()
                .url(url)
                .post(RequestBody.create(payload.toJSONString(), JSON_TYPE))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json");
        if (headerName != null && headerValue != null && !headerValue.isBlank()) {
            rb.header(headerName, headerValue);
        }
        OkHttpClient callClient = client.newBuilder()
                .readTimeout(Duration.ofMillis(Math.max(timeoutMs, 1000L)))
                .build();
        try (Response resp = callClient.newCall(rb.build()).execute()) {
            String body = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                throw new IllegalStateException("HTTP " + resp.code() + ": " + truncate(body, 300));
            }
            if (body.isBlank()) {
                return new JSONObject();
            }
            return JSON.parseObject(body);
        }
    }

    /** 按候选 key 依次查找第一个 JSONArray（兼容 data / items / list / result 等命名）。 */
    static JSONArray firstArray(JSONObject o, String... keys) {
        if (o == null || keys == null) {
            return null;
        }
        for (String k : keys) {
            Object v = o.get(k);
            if (v instanceof JSONArray arr) {
                return arr;
            }
            if (v instanceof JSONObject obj) {
                // 兼容 {"data": {"items": [...]}} 这类一层嵌套
                JSONArray nested = firstArray(obj, keys);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    /** 按候选 key 依次查找第一个非空字符串。 */
    static String firstString(JSONObject o, String... keys) {
        if (o == null || keys == null) {
            return null;
        }
        for (String k : keys) {
            Object v = o.get(k);
            if (v == null) {
                continue;
            }
            String s = String.valueOf(v).trim();
            if (!s.isEmpty() && !"null".equals(s)) {
                return s;
            }
        }
        return null;
    }

    /** 截断长文本，避免整段正文灌进日志。 */
    static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() > max ? s.substring(0, max) + "...(共 " + s.length() + " 字符)" : s;
    }
}
