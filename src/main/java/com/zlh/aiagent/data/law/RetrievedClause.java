package com.zlh.aiagent.data.law;

import com.zlh.aiagent.data.common.RetrievalResult;
import lombok.Data;

import java.util.HashMap;
import java.util.Map;

@Data
public class RetrievedClause implements RetrievalResult {
    private final String content;
    private final String lawName;
    private final String articleNo;
    private final String chapter;
    private final String sourceUrl;
    private final double score;
    private final String docType;
    private final String effectiveDate;      // 生效（施行）日期，来自 metadata 的 effectiveDate
    private final String effectiveDateType;  // 该日期的类型：施行 / 公布 / 修正 / 通过
    private final String validityStatus;     // 效力状态：current 现行有效 / repealed 已废止 / pending 尚未生效
    private final String documentType;       // 文档类别：law / judicial_interpretation / legislative_interpretation / reply ...
    private final String practiceArea;       // 业务领域：民事 / 刑事 / 行政 / 劳动 / 知识产权 ...

    /**
     * 12 参构造器（新增效力状态等四个字段后使用）。
     */
    public RetrievedClause(String content, String lawName, String articleNo, String chapter,
                           String sourceUrl, double score, String docType, String effectiveDate,
                           String effectiveDateType, String validityStatus,
                           String documentType, String practiceArea) {
        this.content = content;
        this.lawName = lawName;
        this.articleNo = articleNo;
        this.chapter = chapter;
        this.sourceUrl = sourceUrl;
        this.score = score;
        this.docType = docType;
        this.effectiveDate = effectiveDate;
        this.effectiveDateType = effectiveDateType;
        this.validityStatus = validityStatus;
        this.documentType = documentType;
        this.practiceArea = practiceArea;
    }

    /**
     * 8 参构造器：保留给旧调用点，新增的四个字段留空。
     */
    public RetrievedClause(String content, String lawName, String articleNo, String chapter,
                           String sourceUrl, double score, String docType, String effectiveDate) {
        this(content, lawName, articleNo, chapter, sourceUrl, score, docType, effectiveDate,
                null, null, null, null);
    }

    @Override
    public String getTitle() {
        if (lawName != null && articleNo != null) {
            return lawName + " " + articleNo;
        }
        return lawName != null ? lawName : "未知法条";
    }

    /**
     * 稳定引用 ID。
     *
     * <p>必须覆写，不能沿用 {@link RetrievalResult} 的默认实现：
     * 默认实现基于 projectName / filePath / className / methodName 拼 key，
     * 而法务域这四个 key 全为 null，会退化成同一个 ":::"，
     * 导致所有法条共用一个 ID，引用去重后只剩 1 条。</p>
     */
    @Override
    public String getSourceId() {
        String key = "law:"
                + (lawName == null ? "" : lawName) + ":"
                + (articleNo == null ? "" : articleNo) + ":"
                + (sourceUrl == null ? "" : sourceUrl);
        return Integer.toHexString(key.hashCode());
    }

    @Override
    public String getSource() {
        return sourceUrl != null ? sourceUrl : "";
    }

    @Override
    public String getCategory() {
        return docType != null ? docType : "LAW";
    }

    @Override
    public double getScore() {
        return score;
    }

    @Override
    public String getMetadata(String key) {
        return switch (key) {
            case "lawName" -> lawName;
            case "articleNo" -> articleNo;
            case "chapter" -> chapter;
            case "sourceUrl" -> sourceUrl;
            case "docType" -> docType;
            case "effectiveDate" -> effectiveDate;
            case "effectiveDateType" -> effectiveDateType;
            case "validityStatus" -> validityStatus;
            case "documentType" -> documentType;
            case "practiceArea" -> practiceArea;
            default -> null;
        };
    }

    @Override
    public Map<String, String> getAllMetadata() {
        Map<String, String> meta = new HashMap<>();
        if (lawName != null) meta.put("lawName", lawName);
        if (articleNo != null) meta.put("articleNo", articleNo);
        if (chapter != null) meta.put("chapter", chapter);
        if (sourceUrl != null) meta.put("sourceUrl", sourceUrl);
        if (docType != null) meta.put("docType", docType);
        if (effectiveDate != null) meta.put("effectiveDate", effectiveDate);
        if (effectiveDateType != null) meta.put("effectiveDateType", effectiveDateType);
        if (validityStatus != null) meta.put("validityStatus", validityStatus);
        if (documentType != null) meta.put("documentType", documentType);
        if (practiceArea != null) meta.put("practiceArea", practiceArea);
        return meta;
    }
}
