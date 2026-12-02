package com.zlh.aiagent.utils;

import com.zlh.aiagent.data.entity.law.RiskItem;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把审查报告的 Markdown 解析成结构化风险项。
 *
 * <p>报告由 {@code ContractReviewAgentService} 的两轮审查产出，并已经过 normalize 归一，
 * 形如：</p>
 * <pre>
 * #### 风险点：违约金过低【高风险】
 * - **原合同条款**：第十二条 违约金为合同总额的 0.1%
 * - **标准要求**：违约金不应低于合同总额的 5%
 * - **法律依据**：根据《民法典》第五百八十五条……[ref:law:民法典:585:http://...]
 * - **修改建议**：建议调整为 5%
 * </pre>
 *
 * <p>解析"原合同条款"字段是为了让前端能拿这段文字去合同全文里查找、滚动并高亮。</p>
 */
public final class RiskReportParser {

    private RiskReportParser() {
    }

    /** 字段行：- **字段名**：值（容忍有无 - 前缀、中英文冒号） */
    private static final Pattern FIELD = Pattern.compile("^\\s*[-*]?\\s*\\*\\*(.+?)\\*\\*\\s*[：:]\\s*(.*)$");
    /** 引用标记 [ref:xxx,yyy] */
    private static final Pattern REF = Pattern.compile("\\[ref:([^\\]]+)]");

    private static final Set<String> F_ORIGINAL = Set.of("原合同条款", "合同条款", "原文");
    private static final Set<String> F_STANDARD = Set.of("标准要求", "Playbook标准", "标准条款");
    private static final Set<String> F_LEGAL = Set.of("法律依据", "法律风险", "依据");
    private static final Set<String> F_SUGGEST = Set.of("修改建议", "建议", "处理建议");

    /**
     * 解析一段已归一化的审查文本。
     *
     * @param normalized 已 normalize 的报告片段
     * @param prefix     风险块前缀（"风险点" 或 "额外风险"）
     * @param source     来源标识（playbook / audit）
     */
    public static List<RiskItem> parse(String normalized, String prefix, String source) {
        List<RiskItem> list = new ArrayList<>();
        if (normalized == null || normalized.isBlank()) {
            return list;
        }

        String headMarker = "#### " + prefix + "：";
        String plainMarker = prefix + "：";
        RiskItem cur = null;
        String lastField = null;

        for (String rawLine : normalized.split("\n")) {
            String line = rawLine.stripTrailing();
            String trimmed = line.trim();

            // 1. 新风险块的标题行
            if (trimmed.startsWith(headMarker) || trimmed.startsWith(plainMarker)) {
                if (cur != null) {
                    list.add(cur);
                }
                cur = new RiskItem();
                cur.setSource(source);
                String title = trimmed.startsWith(headMarker)
                        ? trimmed.substring(headMarker.length())
                        : trimmed.substring(plainMarker.length());
                cur.setRiskLevel(levelOf(title));
                cur.setTitle(stripLevel(title).trim());
                lastField = null;
                continue;
            }

            if (cur == null || trimmed.isEmpty()) {
                continue;
            }

            // 2. 字段行
            Matcher m = FIELD.matcher(line);
            if (m.matches()) {
                String name = m.group(1).trim();
                String value = m.group(2).trim();
                applyField(cur, name, value);
                lastField = name;
            } else if (lastField != null) {
                // 3. 续行：拼接到上一个字段
                appendField(cur, lastField, trimmed);
            }
        }
        if (cur != null) {
            list.add(cur);
        }

        // 4. 后处理
        for (RiskItem r : list) {
            r.setRefIds(extractRefs(r.getLegalBasis()));
            if (r.getTitle() == null || r.getTitle().isBlank()) {
                r.setTitle("未命名风险");
            }
        }
        return list;
    }

    private static void applyField(RiskItem r, String name, String value) {
        if (F_ORIGINAL.contains(name)) {
            r.setOriginalClause(value);
        } else if (F_STANDARD.contains(name)) {
            r.setStandardRequirement(value);
        } else if (F_LEGAL.contains(name)) {
            r.setLegalBasis(value);
        } else if (F_SUGGEST.contains(name)) {
            r.setSuggestion(value);
        }
    }

    private static void appendField(RiskItem r, String name, String more) {
        if (F_ORIGINAL.contains(name)) {
            r.setOriginalClause(join(r.getOriginalClause(), more));
        } else if (F_STANDARD.contains(name)) {
            r.setStandardRequirement(join(r.getStandardRequirement(), more));
        } else if (F_LEGAL.contains(name)) {
            r.setLegalBasis(join(r.getLegalBasis(), more));
        } else if (F_SUGGEST.contains(name)) {
            r.setSuggestion(join(r.getSuggestion(), more));
        }
    }

    private static String join(String a, String b) {
        return (a == null || a.isBlank()) ? b : a + " " + b;
    }

    private static String extractRefs(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher m = REF.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            for (String id : m.group(1).split(",")) {
                String trimmed = id.trim();
                if (trimmed.isEmpty() || sb.indexOf(trimmed) >= 0) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(trimmed);
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static String levelOf(String title) {
        if (title == null) {
            return "MEDIUM";
        }
        if (title.contains("高风险") || title.contains("HIGH")) {
            return "HIGH";
        }
        if (title.contains("中风险") || title.contains("MEDIUM")) {
            return "MEDIUM";
        }
        if (title.contains("低风险") || title.contains("LOW")) {
            return "LOW";
        }
        return "MEDIUM";
    }

    /** 去掉标题里的风险等级标记，只留风险名 */
    private static String stripLevel(String title) {
        if (title == null) {
            return "";
        }
        return title.replaceAll("[【\\[（(]\\s*(高|中|低)风险\\s*[】\\]）)]", "")
                .replaceAll("[【\\[（(]\\s*(HIGH|MEDIUM|LOW)\\s*[】\\]）)]", "")
                .trim();
    }
}
