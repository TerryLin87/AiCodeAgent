package com.zlh.aiagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 法务检索数据源配置（前缀 {@code agent.law}）。
 *
 * <p>本地 Milvus 向量库是基线数据源，始终启用；华宇元典与北大法宝需显式
 * 打开 {@code enabled} 并配置密钥后才参与聚合，默认全部关闭，
 * 因此新代码在未配密钥时行为与改造前完全一致。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "agent.law")
public class LawApiProperties {

    /** 本地 Milvus 向量库数据源开关。 */
    private boolean localMilvus = true;

    /** 本地数据源名（用于日志）。 */
    private String localName = "local";

    /** 聚合后的最终返回条数上限（0 表示沿用调用方 topK）。 */
    private int aggregateTopK = 0;

    private Yuandian yuandian = new Yuandian();

    private Pkulaw pkulaw = new Pkulaw();

    /** 华宇元典开放平台配置。 */
    @Data
    public static class Yuandian {
        private boolean enabled = false;
        private String name = "yuandian";
        private String baseUrl = "https://open.chineselaw.com";
        private String apiKey = "";
        /** 法条关键词检索路径（以开放平台文档为准）。 */
        private String searchPath = "/search/rh_ft_search";
        /** 法条详情路径（按 id 或“法规名 + 条号”取全文）。 */
        private String detailPath = "/search/rh_ft_detail";
        private int topK = 10;
        private long timeoutMs = 8000;
        /** 无分数返回时，首条命中的基准分（按名次递减）。 */
        private double baseScore = 0.55;

        // ==================== 生产级加固（按积分计费，必须限耗） ====================

        /** 检索结果本地缓存时长（分钟）：同一查询在 TTL 内不再发起远端调用。 */
        private long cacheTtlMinutes = 10;

        /** 缓存条数上限（条目数）。 */
        private int cacheMaxSize = 500;

        /**
         * 每日远端调用配额（按检索次数计）。
         * 超出后当日降级为仅本地源，保护试点预算；0 表示不限制。
         */
        private int dailyQuota = 500;
    }

    /** 北大法宝配置（企业 API 走 HTTP；MCP 网关形态另在 MCP 客户端侧配置）。 */
    @Data
    public static class Pkulaw {
        private boolean enabled = false;
        private String name = "pkulaw";
        private String baseUrl = "https://apim-gateway.pkulaw.com";
        private String token = "";
        private String searchPath = "/law/search_article";
        private int topK = 10;
        private long timeoutMs = 8000;
        private double baseScore = 0.55;
    }
}
