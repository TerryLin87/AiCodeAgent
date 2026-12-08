package com.zlh.aiagent.utils;

import com.zlh.aiagent.data.law.RetrievedClause;

import java.util.List;

/**
 * 追溯辅助：把法条列表拼成 "法名 条号(分数)" 短串。
 *
 * <p>用于结构化 JSONL 追溯日志（{@code ReviewTrace}）与检索层日志，
 * 既保留足够的排查信息，又避免整条法条正文灌进日志。</p>
 */
public final class TraceRefs {

    private TraceRefs() {
    }

    /** 拼接法条摘要串（最多 12 条）。 */
    public static String refBrief(List<RetrievedClause> list) {
        return refBrief(list, 12);
    }

    /** 拼接法条摘要串，最多 {@code max} 条，超出部分以 "|…" 结尾。 */
    public static String refBrief(List<RetrievedClause> list, int max) {
        if (list == null || list.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (RetrievedClause c : list) {
            if (c == null) {
                continue;
            }
            if (n >= max) {
                sb.append("|…");
                break;
            }
            if (n > 0) {
                sb.append("|");
            }
            sb.append(c.getLawName() == null ? "" : c.getLawName())
                    .append(" ").append(c.getArticleNo() == null ? "" : c.getArticleNo())
                    .append("(").append(String.format("%.3f", c.getScore())).append(")");
            n++;
        }
        return sb.toString();
    }
}
