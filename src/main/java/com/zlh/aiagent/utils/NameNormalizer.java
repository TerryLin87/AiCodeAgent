package com.zlh.aiagent.utils;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;

/**
 * 主体名称归一化与相似度计算。
 *
 * <p>冲突检索不能只做字符串全等：律所档案里常见简称、曾用名、全称与字号混用。
 * 这里统一做全半角、大小写、标点、空白归一，并剥离公司/律所等类型后缀后计算编辑距离。</p>
 */
public final class NameNormalizer {

    private static final List<String> SUFFIXES = List.of(
            "股份有限公司", "有限责任公司", "集团有限公司", "有限公司",
            "律师事务所", "会计师事务所", "事务所", "分公司", "公司",
            "有限合伙企业", "合伙企业", "有限合伙", "集团", "个体工商户"
    );

    private NameNormalizer() {
    }

    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String s = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return s.replaceAll("[\\s\\p{Punct}，。；：、（）()【】\\[\\]《》〈〉<>\"'·•—－_/\\\\|]+", "");
    }

    /** 去掉公司类型后缀后的核心名称；剩余不足 2 字时保留原值 */
    public static String core(String normalized) {
        if (normalized == null || normalized.isEmpty()) {
            return "";
        }
        String s = normalized;
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String suffix : SUFFIXES) {
                if (s.length() > suffix.length()
                        && s.length() - suffix.length() >= 2
                        && s.endsWith(suffix)) {
                    s = s.substring(0, s.length() - suffix.length());
                    changed = true;
                    break;
                }
            }
        }
        return s;
    }

    /** 归一化编辑距离相似度：0~1 */
    public static double similarity(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        if (a.equals(b)) {
            return 1.0;
        }
        int max = Math.max(a.length(), b.length());
        return 1.0 - (double) levenshtein(a, b) / max;
    }

    private static int levenshtein(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int[] curr = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            curr[0] = i;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= b.length(); j++) {
                int cost = ca == b.charAt(j - 1) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[b.length()];
    }
}
