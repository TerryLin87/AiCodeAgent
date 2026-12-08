package com.zlh.aiagent.data.law;

import lombok.Builder;
import lombok.Data;

/**
 * 统一的法条检索查询参数。
 *
 * <p>屏蔽各数据源（本地向量库 / 华宇元典 / 北大法宝）的字段差异：
 * 聚合器把用户（或模型）的自然语言查询归一化成 {@link LawQuery}，
 * 各数据源自行决定用哪些字段、如何映射到自身接口参数。</p>
 */
@Data
@Builder
public class LawQuery {

    /** 原始查询词（自然语言）。 */
    private String keyword;

    /** 从查询里抽出的精确条号（可选），如 "第二百九十一条"。 */
    private String articleNo;

    /** 从查询里抽出的精确法名（可选）。 */
    private String lawName;

    /** 期望返回条数。 */
    private int topK;

    /** 最低分数阈值（本地向量库用；远端数据源可忽略）。 */
    private Double minScore;

    /**
     * 是否宽召回模式（查询带条号或法名时置 true）。
     * <p>本地向量库据此放宽分数下限并扩大召回，与原实现口径保持一致。</p>
     */
    private boolean broadSearch;

    // ==================== 远端数据源可用到的过滤维度 ====================

    /** 效力状态过滤（可选）：current 现行有效 / repealed 已废止 / pending 尚未生效。 */
    private String validityStatus;

    /** 地域过滤（可选）。 */
    private String region;

    /** 发布日期起（可选，yyyy-MM-dd）。 */
    private String dateFrom;

    /** 发布日期止（可选，yyyy-MM-dd）。 */
    private String dateTo;
}
