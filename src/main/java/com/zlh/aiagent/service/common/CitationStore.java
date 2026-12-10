package com.zlh.aiagent.service.common;

import com.zlh.aiagent.data.common.RetrievalResult;

import java.util.List;
import java.util.Map;

/**
 * 引用缓存抽象：检索结果按 session + sourceId 暂存，供回答后处理反查引用。
 *
 * <p>与业务无关：法条、代码片段、知识库文档都只是 {@link RetrievalResult}。
 * session 可为 null，表示跨线程的全局桶（如 MCP 回调、详情页按 sourceId 反查）。</p>
 */
public interface CitationStore {

    /** 登记单条引用。sessionId 为 null 时写入全局桶。 */
    void register(String sessionId, String sourceId, RetrievalResult result);

    /** 按 sourceId 反查：先会话桶，后全局桶。 */
    RetrievalResult find(String sessionId, String sourceId);

    /** 合并视图：本会话桶 + 全局桶；用于提取引用与白名单校验。 */
    Map<String, RetrievalResult> findAll(String sessionId);

    /**
     * 批量登记并返回 {@code [ref:id1,id2]} 标记；session 取自当前工具执行上下文。
     */
    String registerAll(List<? extends RetrievalResult> results);

    /** 批量登记到指定会话并返回 ref 标记。 */
    String registerAll(String sessionId, List<? extends RetrievalResult> results);

    /** 只清当前会话的引用，全局桶交给 TTL 自然过期。 */
    void clearSession(String sessionId);

    /** 清空全部（仅测试/运维排障使用）。 */
    void clearAll();

    int size();
}
