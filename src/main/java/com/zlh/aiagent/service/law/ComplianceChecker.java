package com.zlh.aiagent.service.law;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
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
 * 法条合规轮的固定检查清单支撑（与 {@link PlaybookRuleReviewer} 同构）。
 *
 * <p>第一轮（Playbook 偏离）的判据是 {@code playbook_rule} 表；第二轮（法条合规）
 * 的判据就是这里的<b>固定合规检查清单</b>。两轮同构后，“报几条风险”都由固定的判据集决定，
 * 模型只负责逐条判定“命中/未命中 + 抽原文 + 给依据”。</p>
 *
 * <ul>
 *   <li><b>条数</b>由清单逐条判定得到：命中几条就是几条，模型不能自行增删；</li>
 *   <li><b>标题 / 等级 / 标准要求</b>取自清单条目本身，与模型措辞无关；</li>
 *   <li>模型只负责从合同里抽取“原条款片段”、给出修改建议与法条依据；</li>
 *   <li><b>判据版本化</b>：{@link #fingerprint(List)} 为清单生成指纹，同版本下重审可复算。</li>
 * </ul>
 *
 * <p>清单聚焦“法定硬伤”两类：违反效力性强制性规定（合同无效 / 条款无效）与法定必备条款缺失。
 * 每条自带 {@code lawQuery}，审查前按条目定向检索本地法条，为该条提供候选条文，
 * 从机制上保证“风险点严格来自本地法条”。</p>
 *
 * <p>纯函数式、非 Spring 组件，便于单独验证。</p>
 */
@Slf4j
public final class ComplianceChecker {

    private ComplianceChecker() {
    }

    /** 引用标记 [ref:xxx,yyy] */
    private static final Pattern REF = Pattern.compile("\\[ref:([^]]+)]");
    /** 从 “C3” 之类的编号里抠出数字 */
    private static final Pattern DIGIT = Pattern.compile("(\\d+)");

    /**
     * 固定合规检查清单：采购 / 买卖合同（本合同类型）的“法定硬伤”最小完备集。
     *
     * <p>条目内容对应《民法典》与《民事诉讼法》的现行规定，作为本轮唯一判据；
     * 清单是代码内置的固定集——这就是“同一份合同重审条数一致”的根本保证。
     * 需要扩充时在此处新增条目即可（新增条目会改变 {@link #fingerprint(List)}，即判据升版）。</p>
     */
    private static final List<CheckItem> DEFAULT_LIST = List.of(
            new CheckItem("COMP-001", "合同效力", "违反效力性强制性规定",
                    "合同内容不得违反法律、行政法规的效力性强制性规定，亦不得违背公序良俗，否则合同无效。",
                    "HIGH", "违反法律行政法规的强制性规定 民事法律行为无效 公序良俗"),
            new CheckItem("COMP-002", "合同效力", "格式条款不合理免责",
                    "采用格式条款订立合同的，提供格式条款一方不合理地免除或者减轻其责任、加重对方责任、"
                            + "限制对方主要权利的，该格式条款无效。",
                    "HIGH", "格式条款 不合理地免除或者减轻其责任 加重对方责任 限制对方主要权利"),
            new CheckItem("COMP-003", "合同效力", "免责条款无效",
                    "合同中造成对方人身损害、以及因故意或者重大过失造成对方财产损失的免责条款无效。",
                    "HIGH", "免责条款 造成对方人身损害 故意或者重大过失造成对方财产损失 无效"),
            new CheckItem("COMP-004", "合同效力", "违约金过分高于损失",
                    "约定的违约金过分高于造成的损失的，当事人可以请求人民法院或者仲裁机构予以适当减少；"
                            + "违约金数额应以实际损失为基础。",
                    "MEDIUM", "违约金 过分高于造成的损失 适当减少"),
            new CheckItem("COMP-005", "必备条款", "合同标的不明确",
                    "合同应当载明标的（货物名称、规格型号、品牌等）；标的不明确的，合同可能不成立或无法履行。",
                    "HIGH", "合同内容 当事人的姓名或者名称和住所 标的 数量"),
            new CheckItem("COMP-006", "必备条款", "数量约定不明",
                    "合同应当载明标的数量；数量约定不明的，将导致履行标准缺失、难以主张违约。",
                    "MEDIUM", "合同内容 标的 数量 价款或者报酬"),
            new CheckItem("COMP-007", "必备条款", "质量与检验期限",
                    "买卖合同应当明确质量标准与检验期限；约定检验期限过短、难以完成全面检验的，"
                            + "该期限仅视为外观瑕疵异议期，隐蔽瑕疵适用质量保证期。",
                    "MEDIUM", "买卖合同 检验期限 过短 外观瑕疵 质量保证期"),
            new CheckItem("COMP-008", "必备条款", "争议解决方式缺失",
                    "合同应当约定明确的争议解决方式（诉讼管辖法院或仲裁机构）；未约定或约定不明的，"
                            + "适用法定管辖，可能使我方被动应诉。",
                    "MEDIUM", "合同纠纷 书面协议选择 被告住所地 合同履行地 人民法院")
    );

    /** 固定清单（只读）。 */
    public static List<CheckItem> defaultCheckList() {
        return DEFAULT_LIST;
    }

    /**
     * 清单指纹：各条目 (key:等级:标准要求) 排序后的 SHA-256 前 16 位。
     *
     * <p>清单内容、顺序、条目任一变化，指纹即变化——这是“判据版本化”的依据；
     * 审查结果会记录当次指纹，用于复盘“用哪一版清单审的”。</p>
     */
    public static String fingerprint(List<CheckItem> items) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (CheckItem it : items) {
            parts.add(it.key + ":" + it.riskLevel + ":" + safe(it.standardText));
        }
        parts.sort(Comparator.naturalOrder());
        return sha256Hex(String.join("|", parts)).substring(0, 16);
    }

    /**
     * 渲染给模型的检查清单：逐条带【C编号】、类别、检查项、标准要求、默认等级。
     * 模型被要求对每一条都给出判定（命中/未命中）。
     */
    public static String renderCheckList(List<CheckItem> items) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            CheckItem it = items.get(i);
            sb.append("【C").append(i + 1).append("】类别：").append(safe(it.category))
                    .append(" ｜ 检查项：").append(safe(it.title)).append("\n");
            sb.append("标准要求：").append(safe(it.standardText)).append("\n");
            sb.append("默认等级：").append(levelLabel(it.riskLevel)).append("\n\n");
        }
        return sb.toString().trim();
    }

    /**
     * 解析模型返回的逐条判定 JSON。
     *
     * <p>容忍四种外层形态：{@code {"results":[...]}} / {@code {"checks":[...]}} /
     * {@code {"risks":[...]}} / 直接数组；字段名兼容 itemIndex/checkIndex/index/key。
     * 解析失败返回 {@code null}，由调用方回退自由文本流程。</p>
     */
    public static List<Judgement> parse(String modelOutput, List<CheckItem> items) {
        if (modelOutput == null || modelOutput.isBlank() || items == null || items.isEmpty()) {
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
                if (arr == null) arr = obj.getJSONArray("checks");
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
                if (idx == null || idx < 1 || idx > items.size()) {
                    continue;
                }
                Judgement j = new Judgement();
                j.item = items.get(idx - 1);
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
            log.warn("[法条合规轮] 模型输出解析失败，回退自由文本流程: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 命中项 → 结构化风险项。标题 / 等级 / 标准要求全部来自清单，模型只贡献原文片段、建议与法条依据。
     *
     * @param judgements  解析结果（hit=true 的进入风险清单）
     * @param listVersion 当次清单指纹
     */
    public static List<RiskItem> toRiskItems(List<Judgement> judgements, String listVersion) {
        List<RiskItem> out = new ArrayList<>();
        if (judgements == null) {
            return out;
        }
        for (Judgement j : judgements) {
            if (j == null || !j.hit || j.item == null) {
                continue;
            }
            RiskItem item = new RiskItem();
            item.setSource("compliance");
            item.setRuleKey(j.item.key);
            item.setRuleSetVersion(listVersion);
            item.setTitle(j.item.title);
            item.setRiskLevel(j.item.riskLevel);
            item.setOriginalClause(j.originalClause);
            item.setStandardRequirement(j.item.standardText);
            item.setLegalBasis(j.legalBasis);
            item.setSuggestion(firstNonBlank(j.suggestion, "按法律要求修订"));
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
            if (j == null || !j.hit || j.item == null) {
                continue;
            }
            sb.append("#### 合规风险：").append(safe(j.item.title))
                    .append("【").append(levelLabel(j.item.riskLevel)).append("】\n");
            sb.append("- **原合同条款**：")
                    .append(firstNonBlank(j.originalClause, "（模型未抽取到原文片段）")).append("\n");
            sb.append("- **标准要求**：").append(safe(j.item.standardText)).append("\n");
            sb.append("- **法律依据**：")
                    .append(firstNonBlank(j.legalBasis, "（本项为法定合规提示，未附本地法条依据）")).append("\n");
            sb.append("- **修改建议**：")
                    .append(firstNonBlank(j.suggestion, "按法律要求修订")).append("\n\n");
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
     * 找出“清单里有、模型没返回”的条目（覆盖度校验用）。
     *
     * <p>按清单对象引用比对——{@link #parse} 时 {@code j.item} 直接取自传入的 items，
     * 因此引用相等即代表该条目已被判定，比按编号比对更可靠（不受模型行号错乱影响）。</p>
     *
     * @return 未被判定的条目子集；全部判定过时返回空列表
     */
    public static List<CheckItem> findMissing(List<CheckItem> items, List<Judgement> judgements) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        Set<CheckItem> judged = Collections.newSetFromMap(new IdentityHashMap<>());
        if (judgements != null) {
            for (Judgement j : judgements) {
                if (j != null && j.item != null) {
                    judged.add(j.item);
                }
            }
        }
        List<CheckItem> missing = new ArrayList<>();
        for (CheckItem it : items) {
            if (!judged.contains(it)) {
                missing.add(it);
            }
        }
        return missing;
    }

    // ============================ 内部工具 ============================

    private static Integer readIndex(JSONObject o) {
        Object v = o.get("itemIndex");
        if (v == null) v = o.get("checkIndex");
        if (v == null) v = o.get("ruleIndex");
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
     * 单条合规检查项。
     *
     * <p>{@code lawQuery} 用于审查前按条目定向检索本地法条，为该条提供候选条文，
     * 从而保证“每一条合规风险都能落到本地法条上”。</p>
     */
    public static class CheckItem {
        /** 稳定业务编号（如 COMP-001），作为风险项的 ruleKey。 */
        public final String key;
        /** 类别：合同效力 / 必备条款。 */
        public final String category;
        /** 固定标题（直接作为风险项标题）。 */
        public final String title;
        /** 固定标准要求（直接作为风险项的标准要求）。 */
        public final String standardText;
        /** 固定风险等级：HIGH / MEDIUM / LOW。 */
        public final String riskLevel;
        /** 定向检索本地法条的关键词。 */
        public final String lawQuery;

        public CheckItem(String key, String category, String title, String standardText,
                         String riskLevel, String lawQuery) {
            this.key = key;
            this.category = category;
            this.title = title;
            this.standardText = standardText;
            this.riskLevel = riskLevel;
            this.lawQuery = lawQuery;
        }
    }

    /**
     * 单条检查项的判定结果。
     */
    public static class Judgement {
        public CheckItem item;
        public boolean hit;
        public String originalClause;
        public String legalBasis;
        public String suggestion;
    }
}
