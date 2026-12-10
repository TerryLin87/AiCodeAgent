package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.entity.law.RiskItem;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 形式与量化核对轮（第三轮）：纯代码判定的确定性规则引擎（与 {PlaybookRuleReviewer}、
 * {ComplianceChecker} 同属一套判据集，但这一轮<b>不经过模型</b>）。
 *
 * <p>设计目的：把“可由代码客观判定”的那部分风险从模型手里彻底收回。前两轮判定依赖模型语义理解，
 * 温度 0 下虽稳定但仍有极小概率漂移；这一轮的结论<b>完全由输入文本决定</b>，同一份合同重跑：
 * 命中项、标题、等级、条数<b>逐字节一致</b>，且不消耗任何 token。</p>
 *
 * <ul>
 *   <li><b>形式主体（FORM）</b>：主体名称、签署盖章栏、签署日期、附件清单等合同形式要件；</li>
 *   <li><b>量化核对（QUANT）</b>：金额载明与大小写一致、违约金约定、定金比例上限、交货与付款期限；</li>
 *   <li><b>条数</b>由规则逐条判定得到：命中几条就是几条，无需去重、无覆盖度问题；</li>
 *   <li><b>标题 / 等级 / 标准要求</b>取自规则本身，与任何模型措辞无关；</li>
 *   <li><b>判据版本化</b>：{@link #fingerprint(List)} 为规则集生成指纹，同版本下重审可复算。</li>
 * </ul>
 *
 * <p>法条依据：每条规则自带 {@code lawQuery}，审查前按规则定向检索本地法条，命中项的“法律依据”
 * 取该规则检索结果的 Top1（由代码选取，不由模型决定），从而与前两轮“严格落到本地法条”保持一致。</p>
 *
 * <p>纯函数式、非 Spring 组件，便于单独验证。金额上限等数值口径见各规则 {@code standardText} 注释。</p>
 */
@Slf4j
public final class DeterministicChecker {

    private DeterministicChecker() {
    }

    /**
     * 主合同标的额 20%：定金法定上限（《民法典》第五百八十六条）。
     */
    private static final BigDecimal DEPOSIT_CAP_RATIO = new BigDecimal("0.20");

    /** 小写金额（含单位换算）：100万 / 1,000,000.00元 / 1.5亿元 */
    private static final Pattern LOWER_AMOUNT = Pattern.compile(
            "([0-9][0-9,，]*(?:\\.[0-9]+)?)\\s*(亿元|万元|亿|万|元)");
    /** 带货币符号的小写金额：¥1,000,000 */
    private static final Pattern SYMBOL_AMOUNT = Pattern.compile(
            "[¥￥]\\s*([0-9][0-9,，]*(?:\\.[0-9]+)?)");
    /** 大写金额：壹佰贰拾万元 / 壹佰万元整 */
    private static final Pattern UPPER_AMOUNT = Pattern.compile(
            "([零壹贰叁肆伍陆柒捌玖拾佰仟万亿两]{2,})\\s*[元圆]");
    /** 定金金额：定金人民币50000元 / 定金为 5 万元 */
    private static final Pattern DEPOSIT_AMOUNT = Pattern.compile(
            "定金[^。；\\n]{0,24}?([0-9][0-9,，]*(?:\\.[0-9]+)?)\\s*(亿元|万元|亿|万|元)");
    /** 签署日期：2026年1月1日 */
    private static final Pattern ANY_DATE = Pattern.compile(
            "[0-9]{4}\\s*年\\s*[0-9]{1,2}\\s*月\\s*[0-9]{1,2}\\s*日");

    private static final Pattern PARTY_A = Pattern.compile(
            "甲\\s*方\\s*(?:[（(][^）)\\n]{0,12}[）)])?\\s*[：:]\\s*([^\\n，,。；;：:]{2,40})");
    private static final Pattern PARTY_B = Pattern.compile(
            "乙\\s*方\\s*(?:[（(][^）)\\n]{0,12}[）)])?\\s*[：:]\\s*([^\\n，,。；;：:]{2,40})");

    // =====================================================================================
    // 规则定义
    // =====================================================================================

    /**
     * 固定规则集：形式主体 4 条 + 量化核对 6 条。
     *
     * <p>每条的判定是纯函数（{@code predicate}），输入合同“事实包”、输出命中说明；
     * 命中即产出风险项，未命中即不产出——同文本必得同结果。</p>
     */
    private static final List<Rule> RULES = List.of(
            // ---------------- 形式主体（FORM） ----------------
            new Rule("FORM-001", "形式主体", "合同主体名称不完整", "HIGH",
                    "合同应当载明双方当事人的姓名或者名称；主体名称缺失将导致当事人不明确，影响合同的成立与主张。",
                    "补充完整的甲、乙双方主体名称（全称），并与营业执照/统一社会信用代码保持一致。",
                    "合同内容 当事人的姓名或者名称和住所",
                    f -> {
                        if (f.hasPartyA && f.hasPartyB) return null;
                        String who = (!f.hasPartyA && !f.hasPartyB) ? "甲方、乙方" : (!f.hasPartyA ? "甲方" : "乙方");
                        return new Hit(f.partySnippet, "未在合同中识别到" + who + "的主体名称");
                    }),
            new Rule("FORM-002", "形式主体", "缺少签署或盖章栏", "HIGH",
                    "合同书形式的合同应当由当事人签名、盖章或者按指印；缺少签署/盖章栏将影响合同成立与证明力。",
                    "在文末补充甲、乙双方签字、盖章栏，并注明签署日期。",
                    "书面形式 合同书 签名 盖章 指印 合同成立",
                    f -> f.hasSeal ? null : new Hit("", "全文未出现“签字/盖章/印章/签署”等签署字样")),
            new Rule("FORM-003", "形式主体", "签署日期缺失", "MEDIUM",
                    "合同宜载明签署日期；日期缺失会影响履行期限起算、诉讼时效及生效时点的认定。",
                    "补充合同签署日期，并确保生效日期不早于签署日期。",
                    "合同内容 履行期限 合同生效时间",
                    f -> f.hasSignDate ? null : new Hit("", "未识别到签署/签订日期")),
            new Rule("FORM-004", "形式主体", "合同附件未列明", "LOW",
                    "合同正文引用附件的，应当附具附件清单或编号，避免附件缺失导致条款无法执行、效力顺序争议。",
                    "补充附件清单与编号，并在正文注明附件与正文的效力顺序。",
                    "合同 附件 组成部分 说明",
                    f -> (f.mentionsAttachment && !f.hasAttachmentList)
                            ? new Hit("", "正文提及“附件”但未识别到附件清单或附件编号") : null),

            // ---------------- 量化核对（QUANT） ----------------
            new Rule("QUANT-001", "量化核对", "合同金额未载明", "HIGH",
                    "合同应当载明标的、数量、价款或者报酬；金额缺失将导致权利义务无法确定。",
                    "在合同中明确合同总价，并同时载明小写与大写金额。",
                    "合同内容 标的 数量 价款或者报酬",
                    f -> f.hasAmount ? null : new Hit("", "未在合同中识别到任何合同金额")),
            new Rule("QUANT-002", "量化核对", "合同金额大、小写不一致", "HIGH",
                    "合同金额大小写应当一致；不一致时通常以大写为准，极易引发结算争议。",
                    "核对并统一大写与小写金额，确保二者完全一致。",
                    "合同 价款 数额 文字 数码 不一致 以文字为准",
                    f -> f.amountCaseConsistent ? null
                            : new Hit(f.amountClause, "小写金额 " + plain(f.amountLower)
                            + " 与大写金额“" + f.amountUpper + "”（" + plain(f.amountUpperValue) + "）不一致")),
            new Rule("QUANT-003", "量化核对", "未约定违约金", "MEDIUM",
                    "合同宜约定违约金或损失赔偿额的计算方法；未约定将增大守约方的举证负担。",
                    "增加违约金条款，明确计算基数、比例及上限，并注意约定不宜过分高于实际损失。",
                    "违约金 损失赔偿额的计算方法 过分高于造成的损失 适当减少",
                    f -> f.hasPenalty ? null : new Hit("", "全文未约定违约金条款")),
            new Rule("QUANT-004", "量化核对", "定金数额超过法定上限", "HIGH",
                    "定金数额不得超过主合同标的额的百分之二十，超过部分不产生定金效力。",
                    "将定金数额调整至不超过合同标的额的20%，超出部分按预付款处理。",
                    "定金 不得超过主合同标的额的百分之二十 超过部分不产生定金的效力",
                    f -> {
                        if (f.depositAmount == null || f.amountLower == null) return null;
                        BigDecimal cap = f.amountLower.multiply(DEPOSIT_CAP_RATIO);
                        return f.depositAmount.compareTo(cap) > 0
                                ? new Hit(f.depositClause, "定金 " + plain(f.depositAmount)
                                + " 超过合同标的额（" + plain(f.amountLower) + "）的20%（上限 "
                                + plain(cap) + "）")
                                : null;
                    }),
            new Rule("QUANT-005", "量化核对", "未约定交货期限", "MEDIUM",
                    "合同应当约定标的物的交付期限；未约定将导致履行时间不确定、逾期责任难以主张。",
                    "补充明确的交货/交付期限，并约定逾期交付的违约责任。",
                    "合同内容 履行期限 交付 标的物",
                    f -> f.hasDeliveryTerm ? null : new Hit("", "未识别到交货/交付期限的约定")),
            new Rule("QUANT-006", "量化核对", "未约定付款期限", "MEDIUM",
                    "合同应当约定价款支付期限；未约定将导致结算依据缺失、资金占用责任难以界定。",
                    "补充明确的付款期限、付款方式与付款节点。",
                    "合同内容 价款或者报酬 支付期限 结算方式",
                    f -> f.hasPaymentTerm ? null : new Hit("", "未识别到付款/结算期限的约定")),
            new Rule("QUANT-007", "量化核对", "付款期限与比例未填列", "MEDIUM",
                    "付款条款的关键期限或比例以空白占位而未填列的，付款节点与结算金额无法确定，易引发争议。",
                    "补全各付款节点的工作日数与预付款/尾款比例，确保付款条件可执行、可举证。",
                    "合同内容 价款或者报酬 支付期限 结算方式",
                    f -> (f.paymentClausePresent && f.paymentTermBlank)
                            ? new Hit(f.paymentClauseSnippet, "付款条款存在以空白占位的期限或比例，尚未填列") : null)
    );

    /** 固定规则集（只读）。 */
    public static List<Rule> defaultRules() {
        return RULES;
    }

    /**
     * 规则集指纹：各条 {@code (key:等级:标准要求)} 排序后的 SHA-256 前 16 位。
     * 规则内容、条数任一变化，指纹即变化——这就是“判据版本化”。
     */
    public static String fingerprint(List<Rule> rules) {
        if (rules == null || rules.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (Rule r : rules) {
            parts.add(r.key + ":" + r.riskLevel + ":" + safe(r.standardText));
        }
        parts.sort(Comparator.naturalOrder());
        return sha256Hex(String.join("|", parts)).substring(0, 16);
    }

    // =====================================================================================
    // 判定
    // =====================================================================================

    /**
     * 对合同文本逐条执行确定性判定。
     *
     * @return 与 {@code rules} 一一对应的判定结果（含未命中项，便于统计与留痕）；判定异常按未命中处理，不中断
     */
    public static List<Finding> check(String contractText, List<Rule> rules) {
        Facts facts = extract(contractText);
        List<Finding> out = new ArrayList<>();
        if (rules == null) {
            return out;
        }
        for (Rule r : rules) {
            Hit hit = null;
            try {
                hit = r.predicate.apply(facts);
            } catch (Exception e) {
                log.warn("[形式量化核对] 规则 {} 判定异常，按未命中处理: {}", r.key, e.getMessage());
            }
            if (hit != null) {
                out.add(new Finding(r, true, hit.originalClause, hit.detail));
            } else {
                out.add(new Finding(r, false, "", ""));
            }
        }
        return out;
    }

    /** 命中条数（用于日志/统计）。 */
    public static int hitCount(List<Finding> findings) {
        if (findings == null) {
            return 0;
        }
        int n = 0;
        for (Finding f : findings) {
            if (f != null && f.hit) {
                n++;
            }
        }
        return n;
    }

    /**
     * 命中项 → 结构化风险项。来源标记 {@code deterministic}，标题/等级/标准要求取自规则，
     * 法条依据取该规则检索到的 Top1（由代码选取）。
     *
     * @param findings  判定结果（仅 hit=true 进入风险清单）
     * @param refByRule 规则 key → 法条依据文本（形如 “《民法典》第五百八十六条 [ref:xxx]”），可为空
     * @param version   当次规则集指纹
     */
    public static List<RiskItem> toRiskItems(List<Finding> findings, Map<String, String> refByRule, String version) {
        List<RiskItem> out = new ArrayList<>();
        if (findings == null) {
            return out;
        }
        for (Finding f : findings) {
            if (f == null || !f.hit || f.rule == null) {
                continue;
            }
            RiskItem item = new RiskItem();
            item.setSource("deterministic");
            item.setRuleKey(f.rule.key);
            item.setRuleSetVersion(version);
            item.setTitle(f.rule.title);
            item.setRiskLevel(f.rule.riskLevel);
            item.setClauseType(f.rule.category);
            item.setOriginalClause(firstNonBlank(f.originalClause, firstNonBlank(f.detail, "")));
            item.setStandardRequirement(f.rule.standardText);
            String basis = refByRule == null ? null : refByRule.get(f.rule.key);
            item.setLegalBasis(firstNonBlank(basis, "（本项为合同形式/量化核对，未附本地法条依据）"));
            item.setSuggestion(firstNonBlank(f.rule.suggestion, "按标准要求修订"));
            item.setRefIds(extractRefIds(basis));
            out.add(item);
        }
        return out;
    }

    /**
     * 命中项 → 报告正文 Markdown（字段名与既有 {@code RiskReportParser} 保持一致，可直接解析）。
     */
    public static String toMarkdown(List<Finding> findings, Map<String, String> refByRule) {
        if (findings == null || findings.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Finding f : findings) {
            if (f == null || !f.hit || f.rule == null) {
                continue;
            }
            String basis = refByRule == null ? null : refByRule.get(f.rule.key);
            sb.append("#### 核对项：").append(safe(f.rule.title))
                    .append("【").append(levelLabel(f.rule.riskLevel)).append("】\n");
            sb.append("- **原合同条款**：")
                    .append(firstNonBlank(f.originalClause, firstNonBlank(f.detail, "（未抽取到原文片段）")))
                    .append("\n");
            sb.append("- **标准要求**：").append(safe(f.rule.standardText)).append("\n");
            sb.append("- **法律依据**：")
                    .append(firstNonBlank(basis, "（本项为合同形式/量化核对，未附本地法条依据）")).append("\n");
            sb.append("- **修改建议**：")
                    .append(firstNonBlank(f.rule.suggestion, "按标准要求修订")).append("\n\n");
        }
        return sb.toString().trim();
    }

    // =====================================================================================
    // 合同事实包抽取
    // =====================================================================================

    /**
     * 从合同全文抽取本规则集需要的客观事实。
     * 抽取一律“保守”：识别不到即视为缺失/无法比较，宁可漏报也不臆断。
     */
    public static Facts extract(String contractText) {
        Facts f = new Facts();
        String text = contractText == null ? "" : contractText;
        f.raw = text;

        // 主体
        Matcher ma = PARTY_A.matcher(text);
        if (ma.find()) {
            f.partyA = ma.group(1).trim();
        }
        Matcher mb = PARTY_B.matcher(text);
        if (mb.find()) {
            f.partyB = mb.group(1).trim();
        }
        f.hasPartyA = !f.partyA.isEmpty();
        f.hasPartyB = !f.partyB.isEmpty();
        f.partySnippet = buildPartySnippet(text);

        // 签署 / 盖章
        f.hasSeal = containsAny(text, "盖章", "签字", "印章", "公章", "签署", "盖章处", "（签章）");

        // 签署日期：显式“签署/签订日期”字样，或文本末尾出现日期（签署日期通常在文末）
        f.hasSignDate = hasExplicitSignDate(text) || tailHasDate(text);

        // 金额
        f.amountLower = maxLowerAmount(text);
        BigDecimal upperValue = maxUpperAmount(text);
        f.amountUpperValue = upperValue;
        f.amountUpper = upperValue == null ? "" : upperValue.toPlainString();
        f.hasAmount = f.amountLower != null || upperValue != null;
        f.amountClause = amountClause(text);
        if (f.amountLower != null && upperValue != null) {
            f.amountCaseConsistent = f.amountLower.compareTo(upperValue) == 0;
        } else {
            // 只有一侧金额时无法比较，不判定为不一致（保守）
            f.amountCaseConsistent = true;
        }

        // 违约金
        f.hasPenalty = text.contains("违约金");

        // 定金
        Matcher md = DEPOSIT_AMOUNT.matcher(text);
        if (md.find()) {
            f.depositAmount = toYuan(md.group(1), md.group(2));
            f.depositClause = lineOf(text, md.start());
        }

        // 交货 / 付款期限
        f.hasDeliveryTerm = containsAny(text, "交货期", "交付期", "交货时间", "交付时间", "供货期",
                "发货期", "交货日期", "交付日期", "交付之日", "交货之日");
        f.hasPaymentTerm = containsAny(text, "付款期", "支付期", "付款时间", "支付时间",
                "付款日", "结算期", "付款期限", "支付期限", "付款节点",
                // 结构化表述：有付款方式/支付节点，即使具体期限或比例待填，也不属于“未约定”
                "付款方式", "支付方式", "支付预付款", "支付余款", "支付尾款", "验收合格后");
        f.paymentClausePresent = containsAny(text, "预付款", "余款", "尾款", "付款方式", "支付方式");
        for (String line : text.split("\n")) {
            String t = line.trim();
            if ((t.contains("付款") || t.contains("支付")) && t.matches(".*[_＿]{2,}.*")) {
                f.paymentTermBlank = true;
                if (f.paymentClauseSnippet.isEmpty() && t.length() <= 160) {
                    f.paymentClauseSnippet = t;
                }
            }
        }

        // 附件
        f.mentionsAttachment = text.contains("附件");
        f.hasAttachmentList = containsAny(text, "附件一", "附件二", "附件三", "附件1", "附件2", "附件3",
                "附件清单", "附件：", "附件:", "附 件 清 单");

        return f;
    }

    // =====================================================================================
    // 抽取工具
    // =====================================================================================

    private static String buildPartySnippet(String text) {
        for (String line : text.split("\n")) {
            String t = line.trim();
            if ((t.contains("甲方") || t.contains("乙方")) && t.length() <= 120) {
                return t;
            }
        }
        return "";
    }

    private static boolean hasExplicitSignDate(String text) {
        return Pattern.compile("(签订日期|签署日期|签约日期|签字日期|签订时间|签署时间)\\s*[：:]?\\s*[^\\n]{0,12}[0-9]")
                .matcher(text).find();
    }

    private static boolean tailHasDate(String text) {
        if (text.isEmpty()) {
            return false;
        }
        int from = Math.max(0, text.length() - 300);
        return ANY_DATE.matcher(text.substring(from)).find();
    }

    private static BigDecimal maxLowerAmount(String text) {
        BigDecimal max = null;
        Matcher m = LOWER_AMOUNT.matcher(text);
        while (m.find()) {
            BigDecimal v = toYuan(m.group(1), m.group(2));
            if (v != null && (max == null || v.compareTo(max) > 0)) {
                max = v;
            }
        }
        Matcher s = SYMBOL_AMOUNT.matcher(text);
        while (s.find()) {
            BigDecimal v = toYuan(s.group(1), "元");
            if (v != null && (max == null || v.compareTo(max) > 0)) {
                max = v;
            }
        }
        return max;
    }

    private static BigDecimal maxUpperAmount(String text) {
        BigDecimal max = null;
        Matcher m = UPPER_AMOUNT.matcher(text);
        while (m.find()) {
            BigDecimal v = parseChineseNumber(m.group(1));
            if (v != null && v.signum() > 0 && (max == null || v.compareTo(max) > 0)) {
                max = v;
            }
        }
        return max;
    }

    private static String amountClause(String text) {
        Matcher m = LOWER_AMOUNT.matcher(text);
        if (m.find()) {
            return lineOf(text, m.start());
        }
        Matcher s = SYMBOL_AMOUNT.matcher(text);
        if (s.find()) {
            return lineOf(text, s.start());
        }
        return "";
    }

    /** 取包含指定下标的那一行（去首尾空白）。 */
    private static String lineOf(String text, int index) {
        if (text == null || text.isEmpty() || index < 0 || index >= text.length()) {
            return "";
        }
        int start = text.lastIndexOf('\n', index);
        int end = text.indexOf('\n', index);
        start = start < 0 ? 0 : start + 1;
        end = end < 0 ? text.length() : end;
        return text.substring(start, end).trim();
    }

    private static BigDecimal toYuan(String num, String unit) {
        try {
            BigDecimal n = new BigDecimal(num.replace(",", "").replace("，", ""));
            if (unit == null) {
                return n;
            }
            return switch (unit) {
                case "亿元", "亿" -> n.multiply(new BigDecimal("100000000"));
                case "万元", "万" -> n.multiply(new BigDecimal("10000"));
                default -> n;
            };
        } catch (Exception e) {
            return null;
        }
    }

    /** 大写金额 → 数值（仅处理“元”及以上整数部分，忽略角分）。无法解析返回 null。 */
    static BigDecimal parseChineseNumber(String upper) {
        if (upper == null || upper.isBlank()) {
            return null;
        }
        long result = 0;   // 已结算的部分
        long section = 0;  // 当前节（万以下）
        long number = 0;   // 当前数字
        boolean any = false;
        for (char c : upper.toCharArray()) {
            int d = digitOf(c);
            if (d >= 0) {
                number = d;
                any = true;
                continue;
            }
            int u = unitOf(c);
            if (u > 0) {
                section += (number == 0 ? 1 : number) * u;
                number = 0;
                any = true;
            } else if (c == '万') {
                section += number;
                result += section * 10000L;
                section = 0;
                number = 0;
                any = true;
            } else if (c == '亿') {
                section += number;
                result = (result + section) * 100000000L;
                section = 0;
                number = 0;
                any = true;
            }
        }
        if (!any) {
            return null;
        }
        return BigDecimal.valueOf(result + section + number);
    }

    private static int digitOf(char c) {
        return switch (c) {
            case '零' -> 0;
            case '壹', '一' -> 1;
            case '贰', '两', '二' -> 2;
            case '叁', '三' -> 3;
            case '肆', '四' -> 4;
            case '伍', '五' -> 5;
            case '陆', '六' -> 6;
            case '柒', '七' -> 7;
            case '捌', '八' -> 8;
            case '玖', '九' -> 9;
            default -> -1;
        };
    }

    private static int unitOf(char c) {
        return switch (c) {
            case '拾', '十' -> 10;
            case '佰', '百' -> 100;
            case '仟', '千' -> 1000;
            default -> -1;
        };
    }

    private static boolean containsAny(String text, String... keys) {
        for (String k : keys) {
            if (text.contains(k)) {
                return true;
            }
        }
        return false;
    }

    private static String extractRefIds(String basis) {
        if (basis == null || basis.isBlank()) {
            return null;
        }
        Matcher m = Pattern.compile("\\[ref:([^]]+)]").matcher(basis);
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

    private static String plain(BigDecimal v) {
        if (v == null) {
            return "";
        }
        return v.stripTrailingZeros().toPlainString();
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

    // =====================================================================================
    // 数据结构
    // =====================================================================================

    /**
     * 单条确定性规则。
     */
    public static final class Rule {
        /** 稳定业务编号（如 FORM-001），作为风险项的 ruleKey。 */
        public final String key;
        /** 类别：形式主体 / 量化核对。 */
        public final String category;
        /** 固定标题（直接作为风险项标题）。 */
        public final String title;
        /** 固定风险等级：HIGH / MEDIUM / LOW。 */
        public final String riskLevel;
        /** 固定标准要求（直接作为风险项的标准要求）。 */
        public final String standardText;
        /** 固定修改建议。 */
        public final String suggestion;
        /** 定向检索本地法条的关键词。 */
        public final String lawQuery;
        /** 判定函数：命中返回 Hit，未命中返回 null。 */
        final Function<Facts, Hit> predicate;

        public Rule(String key, String category, String title, String riskLevel, String standardText,
                    String suggestion, String lawQuery, Function<Facts, Hit> predicate) {
            this.key = key;
            this.category = category;
            this.title = title;
            this.riskLevel = riskLevel;
            this.standardText = standardText;
            this.suggestion = suggestion;
            this.lawQuery = lawQuery;
            this.predicate = predicate;
        }
    }

    /** 命中说明：原文片段 + 具体判定说明。 */
    public static final class Hit {
        public final String originalClause;
        public final String detail;

        public Hit(String originalClause, String detail) {
            this.originalClause = originalClause;
            this.detail = detail;
        }
    }

    /** 单条规则的判定结果。 */
    public static final class Finding {
        public final Rule rule;
        public final boolean hit;
        public final String originalClause;
        public final String detail;

        Finding(Rule rule, boolean hit, String originalClause, String detail) {
            this.rule = rule;
            this.hit = hit;
            this.originalClause = originalClause;
            this.detail = detail;
        }
    }

    /**
     * 合同事实包：本规则集判定所需的全部客观事实，由 {@link #extract(String)} 一次性抽取。
     */
    public static final class Facts {
        public String raw = "";
        /** 甲方 / 乙方主体名称 */
        public String partyA = "";
        public String partyB = "";
        public boolean hasPartyA;
        public boolean hasPartyB;
        public String partySnippet = "";
        /** 是否出现签署/盖章字样 */
        public boolean hasSeal;
        /** 是否存在签署日期 */
        public boolean hasSignDate;
        /** 是否载明金额 */
        public boolean hasAmount;
        /** 小写金额（取全文最大，已折算为元） */
        public BigDecimal amountLower;
        /** 大写金额（取全文最大，已折算为元） */
        public BigDecimal amountUpperValue;
        /** 大写金额原文 */
        public String amountUpper = "";
        /** 大小写是否一致（仅当二者都能解析时才比较，否则视为一致） */
        public boolean amountCaseConsistent = true;
        /** 金额所在行（用于原文定位） */
        public String amountClause = "";
        /** 是否约定违约金 */
        public boolean hasPenalty;
        /** 定金金额（已折算为元） */
        public BigDecimal depositAmount;
        /** 定金所在行 */
        public String depositClause = "";
        /** 是否约定交货/交付期限 */
        public boolean hasDeliveryTerm;
        /** 是否约定付款/结算期限（含“付款方式/验收合格后支付”等结构） */
        public boolean hasPaymentTerm;
        /** 是否存在付款条款结构（含预付款/余款等），但关键期限或比例是否空白另看 paymentTermBlank */
        public boolean paymentClausePresent;
        /** 付款条款中是否存在空白占位的期限/比例（如“____个工作日内支付预付款____%”） */
        public boolean paymentTermBlank;
        /** 付款条款所在行（用于原文定位） */
        public String paymentClauseSnippet = "";
        /** 正文是否提及附件 */
        public boolean mentionsAttachment;
        /** 是否有附件清单 / 编号 */
        public boolean hasAttachmentList;

        public Map<String, Object> toDebugMap() {
            Map<String, Object> m = new HashMap<>();
            m.put("hasPartyA", hasPartyA);
            m.put("hasPartyB", hasPartyB);
            m.put("hasSeal", hasSeal);
            m.put("hasSignDate", hasSignDate);
            m.put("hasAmount", hasAmount);
            m.put("amountLower", amountLower);
            m.put("amountUpper", amountUpper);
            m.put("amountCaseConsistent", amountCaseConsistent);
            m.put("hasPenalty", hasPenalty);
            m.put("depositAmount", depositAmount);
            m.put("hasDeliveryTerm", hasDeliveryTerm);
            m.put("hasPaymentTerm", hasPaymentTerm);
            m.put("paymentClausePresent", paymentClausePresent);
            m.put("paymentTermBlank", paymentTermBlank);
            m.put("mentionsAttachment", mentionsAttachment);
            m.put("hasAttachmentList", hasAttachmentList);
            return m;
        }
    }
}
