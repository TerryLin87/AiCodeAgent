package com.zlh.aiagent.service.law;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.zlh.aiagent.data.entity.law.PlaybookRule;
import com.zlh.aiagent.data.entity.law.RiskItem;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Playbook 规则驱动的审查支撑。
 *
 * <p>核心目的：把“报几条风险、每条什么标题、什么等级”从模型手里收回到规则库。</p>
 * <ul>
 *   <li><b>条数</b>由 {@code playbook_rule} 表逐条判定得到，命中几条就是几条，模型不能自行增删；</li>
 *   <li><b>标题 / 等级 / 标准要求</b>取自规则本身，与模型措辞无关；</li>
 *   <li>模型只负责从合同里抽取“原条款片段”、给出修改建议与法条依据；</li>
 *   <li><b>判据版本化</b>：{@link #fingerprint(List)} 为规则集生成指纹，同一版规则下重审结果可复算，
 *       规则升版即换指纹，而不是回放旧记录。</li>
 * </ul>
 *
 * <p>纯函数式、非 Spring 组件，便于单独验证。</p>
 */
@Slf4j
public final class PlaybookRuleReviewer {

    private PlaybookRuleReviewer() {
    }

    /** 引用标记 [ref:xxx,yyy] */
    private static final Pattern REF = Pattern.compile("\\[ref:([^]]+)]");
    /** 从 “R3” 之类的编号里抠出数字 */
    private static final Pattern DIGIT = Pattern.compile("(\\d+)");

    /**
     * 规则集指纹：合同类型 + 各规则 (ruleKey:version:标准要求:等级) 排序后的 SHA-256 前 16 位。
     *
     * <p>规则内容、顺序、版本任一变化，指纹即变化——这正是判据版本化的依据。</p>
     */
    public static String fingerprint(List<PlaybookRule> rules) {
        if (rules == null || rules.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (PlaybookRule r : rules) {
            parts.add(normalizeRuleKey(r) + ":" + versionOf(r) + ":"
                    + safe(r.getStandardText()) + ":" + safe(r.getRiskLevel()));
        }
        parts.sort(Comparator.naturalOrder());
        return sha256Hex(String.join("|", parts)).substring(0, 16);
    }

    /** 规则稳定业务编号：优先用库里的 ruleKey，缺失时退化为 contractType:clauseType。 */
    public static String normalizeRuleKey(PlaybookRule r) {
        if (r == null) {
            return "";
        }
        if (r.getRuleKey() != null && !r.getRuleKey().isBlank()) {
            return r.getRuleKey().trim();
        }
        return safe(r.getContractType()) + ":" + safe(r.getClauseType());
    }

    /** 规则版本：缺失按 1 处理。 */
    public static int versionOf(PlaybookRule r) {
        return (r != null && r.getVersion() != null) ? r.getVersion() : 1;
    }

    /**
     * 渲染给模型的规则清单：逐条带【R编号】、条款类型、标准要求、风险提示、默认等级。
     * 模型被要求对每一条都给出判定（命中/未命中）。
     */
    public static String renderRuleList(List<PlaybookRule> rules) {
        if (rules == null || rules.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rules.size(); i++) {
            PlaybookRule r = rules.get(i);
            sb.append("【R").append(i + 1).append("】条款类型：").append(safe(r.getClauseType())).append("\n");
            sb.append("标准要求：").append(safe(r.getStandardText())).append("\n");
            if (r.getRiskWarning() != null && !r.getRiskWarning().isBlank()) {
                sb.append("风险提示：").append(r.getRiskWarning().trim()).append("\n");
            }
            sb.append("默认等级：").append(levelLabel(r.getRiskLevel())).append("\n\n");
        }
        return sb.toString().trim();
    }

    /**
     * 解析模型返回的逐条判定 JSON。
     *
     * <p>容忍三种外层形态：{@code {"results":[...]}} / {@code {"risks":[...]}} / 直接数组；
     * 字段名兼容 ruleIndex/index/ruleKey/key。解析失败返回 {@code null}，由调用方回退自由文本流程。</p>
     */
    public static List<Judgement> parse(String modelOutput, List<PlaybookRule> rules) {
        if (modelOutput == null || modelOutput.isBlank() || rules == null || rules.isEmpty()) {
            return null;
        }
        String json = extractJson(modelOutput);
        if (json == null) {
            return null;
        }
        try {
            JSONArray arr;
            String trimmed = json.trim();
            if (trimmed.startsWith("[")) {
                arr = JSON.parseArray(trimmed);
            } else {
                JSONObject obj = JSON.parseObject(trimmed);
                arr = obj.getJSONArray("results");
                if (arr == null) arr = obj.getJSONArray("risks");
                if (arr == null) arr = obj.getJSONArray("list");
            }
            if (arr == null) {
                return null;
            }
            List<Judgement> list = new ArrayList<>();
            for (int i = 0; i < arr.size(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (o == null) {
                    continue;
                }
                Integer idx = readIndex(o);
                if (idx == null || idx < 1 || idx > rules.size()) {
                    continue;
                }
                Judgement j = new Judgement();
                j.rule = rules.get(idx - 1);
                j.hit = readBool(o, "hit", "matched", "isRisk", "hasRisk");
                j.originalClause = firstNonBlank(
                        o.getString("originalClause"), o.getString("clause"), o.getString("original"));
                j.legalBasis = firstNonBlank(
                        o.getString("legalBasis"), o.getString("law"), o.getString("reference"));
                j.suggestion = firstNonBlank(o.getString("suggestion"), o.getString("advice"));
                list.add(j);
            }
            return list;
        } catch (Exception e) {
            log.warn("[规则驱动审查] 模型输出解析失败，回退自由文本流程: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 命中项 → 结构化风险项。标题 / 等级 / 标准要求全部来自规则，模型只贡献原文片段、建议与法条依据。
     *
     * @param judgements    解析结果（hit=true 的进入风险清单）
     * @param ruleSetVersion 当次规则集指纹
     */
    public static List<RiskItem> toRiskItems(List<Judgement> judgements, String ruleSetVersion) {
        List<RiskItem> out = new ArrayList<>();
        if (judgements == null) {
            return out;
        }
        for (Judgement j : judgements) {
            if (j == null || !j.hit || j.rule == null) {
                continue;
            }
            RiskItem item = new RiskItem();
            item.setSource("playbook");
            item.setRuleKey(normalizeRuleKey(j.rule));
            item.setRuleSetVersion(ruleSetVersion);
            item.setTitle(firstNonBlank(j.rule.getClauseType(), "Playbook 偏离"));
            item.setRiskLevel(levelCode(j.rule.getRiskLevel()));
            item.setOriginalClause(j.originalClause);
            item.setStandardRequirement(j.rule.getStandardText());
            item.setLegalBasis(j.legalBasis);
            item.setSuggestion(firstNonBlank(j.suggestion, j.rule.getRiskWarning(), "按标准要求修订"));
            item.setRefIds(extractRefIds(j.legalBasis));
            out.add(item);
        }
        return out;
    }

    /**
     * 命中项 → 报告正文 Markdown（与既有 {@code RiskReportParser} 的字段格式保持一致，可直接解析）。
     */
    public static String toMarkdown(List<Judgement> judgements) {
        if (judgements == null || judgements.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Judgement j : judgements) {
            if (j == null || !j.hit || j.rule == null) {
                continue;
            }
            sb.append("#### 风险点：").append(safe(j.rule.getClauseType()))
                    .append("【").append(levelLabel(j.rule.getRiskLevel())).append("】\n");
            sb.append("- **原合同条款**：")
                    .append(firstNonBlank(j.originalClause, "（模型未抽取到原文片段）")).append("\n");
            sb.append("- **标准要求**：").append(safe(j.rule.getStandardText())).append("\n");
            sb.append("- **法律依据**：")
                    .append(firstNonBlank(j.legalBasis, "（本项为 Playbook 标准偏离，未附法条依据）")).append("\n");
            sb.append("- **修改建议**：")
                    .append(firstNonBlank(j.suggestion, j.rule.getRiskWarning(), "按标准要求修订")).append("\n\n");
        }
        return sb.toString().trim();
    }

    /** 命中条数（用于日志/统计）。 */
    public static int hitCount(List<Judgement> judgements) {
        if (judgements == null) {
            return 0;
        }
        int n = 0;
        for (Judgement j : judgements) {
            if (j != null && j.hit) {
                n++;
            }
        }
        return n;
    }

    /**
     * 找出“清单里有、模型没返回”的规则（覆盖度校验用）。
     *
     * <p>按规则对象引用比对——{@link #parse} 时 {@code j.rule} 直接取自传入的 rules，
     * 因此引用相等即代表该规则已被判定，比按编号比对更可靠（不受模型行号错乱影响）。</p>
     *
     * @return 未被判定的规则子集；全部判定过时返回空列表
     */
    public static List<PlaybookRule> findMissing(List<PlaybookRule> rules, List<Judgement> judgements) {
        if (rules == null || rules.isEmpty()) {
            return List.of();
        }
        Set<PlaybookRule> judged = Collections.newSetFromMap(new IdentityHashMap<>());
        if (judgements != null) {
            for (Judgement j : judgements) {
                if (j != null && j.rule != null) {
                    judged.add(j.rule);
                }
            }
        }
        List<PlaybookRule> missing = new ArrayList<>();
        for (PlaybookRule r : rules) {
            if (!judged.contains(r)) {
                missing.add(r);
            }
        }
        return missing;
    }

    // ============================ 内部工具 ============================

    private static Integer readIndex(JSONObject o) {
        Object v = o.get("ruleIndex");
        if (v == null) v = o.get("index");
        if (v == null) v = o.get("ruleKey");
        if (v == null) v = o.get("key");
        if (v == null) return null;
        if (v instanceof Number n) {
            return n.intValue();
        }
        String s = String.valueOf(v).trim();
        if (s.matches("\\d+")) {
            return Integer.parseInt(s);
        }
        Matcher m = DIGIT.matcher(s);
        return m.find() ? Integer.parseInt(m.group(1)) : null;
    }

    private static boolean readBool(JSONObject o, String... keys) {
        for (String k : keys) {
            Object v = o.get(k);
            if (v == null) {
                continue;
            }
            if (v instanceof Boolean b) {
                return b;
            }
            String s = String.valueOf(v).trim().toLowerCase();
            if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) {
                return true;
            }
            if ("false".equals(s) || "0".equals(s) || "no".equals(s)) {
                return false;
            }
        }
        return false;
    }

    private static String extractJson(String raw) {
        String s = raw.replaceAll("(?s)```(?:json)?\\s*(.*?)\\s*```", "$1").trim();
        int objStart = s.indexOf('{');
        int arrStart = s.indexOf('[');
        int start;
        if (arrStart >= 0 && (objStart < 0 || arrStart < objStart)) {
            start = arrStart;
        } else {
            start = objStart;
        }
        if (start < 0) {
            return null;
        }
        char close = s.charAt(start) == '[' ? ']' : '}';
        int end = s.lastIndexOf(close);
        return end > start ? s.substring(start, end + 1) : null;
    }

    private static String extractRefIds(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher m = REF.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            for (String id : m.group(1).split(",")) {
                String t = id.trim();
                if (t.isEmpty() || sb.indexOf(t) >= 0) {
                    continue;
                }
                if (!sb.isEmpty()) {
                    sb.append(',');
                }
                sb.append(t);
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private static String levelLabel(String level) {
        if (level == null) {
            return "中风险";
        }
        String u = level.trim().toUpperCase();
        if ("HIGH".equals(u) || level.contains("高")) {
            return "高风险";
        }
        if ("LOW".equals(u) || level.contains("低")) {
            return "低风险";
        }
        return "中风险";
    }

    private static String levelCode(String level) {
        if (level == null) {
            return "MEDIUM";
        }
        String u = level.trim().toUpperCase();
        if ("HIGH".equals(u) || level.contains("高")) {
            return "HIGH";
        }
        if ("LOW".equals(u) || level.contains("低")) {
            return "LOW";
        }
        return "MEDIUM";
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    /**
     * 单条规则的判定结果。
     */
    public static final class Judgement {
        public PlaybookRule rule;
        public boolean hit;
        public String originalClause;
        public String legalBasis;
        public String suggestion;
    }
}
