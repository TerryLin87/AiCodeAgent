package com.zlh.aiagent.instances;

import com.zlh.aiagent.data.law.LawQuery;
import com.zlh.aiagent.data.law.RetrievedClause;

import java.util.List;

/**
 * 法条数据源抽象。
 *
 * <p>本地 Milvus 向量库、华宇元典开放平台、北大法宝等实现同一接口，
 * 由 {@code LawRetrievalService} 统一聚合，切换 / 新增数据源不需要改动主链路。</p>
 *
 * <p>实现约定：检索失败不要向外抛导致主链路中断——推荐由实现内部捕获并返回空列表，
 * 或抛出后由聚合器容错；但无论如何，<b>单源失败不得影响其他源的召回</b>。</p>
 */
public interface ILawDataSource {

    /** 数据源名（用于日志与排查），如 {@code local} / {@code yuandian} / {@code pkulaw}。 */
    String name();

    /** 是否启用：未启用或未配置密钥时返回 false，聚合器跳过。 */
    default boolean enabled() {
        return true;
    }

    /** 检索法条；返回 null 视为空结果。 */
    List<RetrievedClause> search(LawQuery query);
}
