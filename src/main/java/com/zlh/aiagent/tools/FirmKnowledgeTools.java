package com.zlh.aiagent.tools;

import com.zlh.aiagent.service.law.DraftService;
import com.zlh.aiagent.service.law.KnowledgeService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 律所知识库与文书起草工具（进程内执行）。
 *
 * <p>与法条/合同 MCP 工具不同，这两个工具直接调用本服务，工具线程即对话线程，
 * 因此租户与用户身份取自 ThreadLocal（SSE 线程已在 ChatController 中恢复上下文）。</p>
 */
@Slf4j
@Component
public class FirmKnowledgeTools {

    private static final int KB_TOP_K = 5;
    private static final double KB_MIN_SCORE = 0.35;
    /** 返回给模型的草稿正文上限，避免超长文书撑爆上下文；完整内容在文书起草页 */
    private static final int DRAFT_RETURN_MAX_CHARS = 6000;

    @Autowired
    private KnowledgeService knowledgeService;

    @Autowired
    private DraftService draftService;

    @Tool("检索律所内部知识库（合同模板、办案笔记、内部制度、法规汇编）。"
            + "当用户询问律所内部规定、办案规范、合同模板条款，或需要所内资料佐证时使用。"
            + "query 用核心关键词（如“合同用印审批流程”“劳动争议办案要点”），不要整段复述问题。"
            + "引用结果时注明来源标题。")
    public String searchFirmKnowledge(
            @P("检索关键词，如：合同用印审批流程") String query) {
        if (query == null || query.isBlank()) {
            return "检索关键词不能为空。";
        }
        try {
            Map<String, Object> result = knowledgeService.search(query, KB_TOP_K, KB_MIN_SCORE);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) result.get("list");
            if (items == null || items.isEmpty()) {
                return "律所知识库未检索到与「" + query + "」相关的内容。";
            }
            StringBuilder sb = new StringBuilder("【律所知识库检索结果】\n");
            for (Map<String, Object> item : items) {
                sb.append("- 来源：").append(item.get("title"))
                        .append("（").append(categoryLabel(string(item.get("category"))))
                        .append("，相似度 ").append(item.get("score")).append("）\n");
                sb.append("  ").append(oneLine(string(item.get("snippet")))).append("\n");
            }
            sb.append("\n以上为所内资料，引用时请注明来源标题；仅供参考，须经承办律师复核。");
            return sb.toString();
        } catch (Exception e) {
            log.warn("知识库检索工具失败: {}", e.getMessage());
            return "知识库检索失败：" + e.getMessage();
        }
    }

    @Tool("根据模板和案件信息起草律所文书。当用户要求起草/撰写起诉状、答辩状、律师函或法律意见书时使用。"
            + "templateType 取值：CIVIL_COMPLAINT（民事起诉状）、DEFENSE_STATEMENT（民事答辩状）、"
            + "LAWYER_LETTER（律师函）、LEGAL_OPINION（法律意见书）；"
            + "caseId 可为空，关联案件后自动带入案号、法院、当事人与案情摘要；"
            + "instructions 填写诉讼请求、关键事实与特别要求。")
    public String draftLegalDocument(
            @P("文书类型：CIVIL_COMPLAINT / DEFENSE_STATEMENT / LAWYER_LETTER / LEGAL_OPINION") String templateType,
            @P("关联案件ID，可为空") Integer caseId,
            @P("补充要求：诉讼请求、关键事实、特别说明") String instructions) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("templateType", templateType);
            if (caseId != null) {
                body.put("caseId", caseId.longValue());
            }
            if (instructions != null && !instructions.isBlank()) {
                body.put("instructions", instructions);
            }
            Map<String, Object> result = draftService.generate(body);
            String content = string(result.get("content"));
            if (content.length() > DRAFT_RETURN_MAX_CHARS) {
                content = content.substring(0, DRAFT_RETURN_MAX_CHARS) + "\n……（完整内容请在「文书起草」页查看）";
            }
            return "已生成草稿《" + result.get("title") + "》（draftId=" + result.get("id")
                    + "），可在「文书起草」页继续编辑并导出 Word。\n\n" + content;
        } catch (IllegalArgumentException e) {
            return "文书起草失败：" + e.getMessage();
        } catch (Exception e) {
            log.error("文书起草工具失败", e);
            return "文书起草失败：" + e.getMessage();
        }
    }

    @Tool("计算法律期限/日期：在基准日期上加减天数、月数、年数或工作日。"
            + "适用于诉讼时效、上诉期、履行期、举证期限等日期推算。"
            + "工作日按周一至周五计算，不含法定节假日，节假日顺延需人工复核。")
    public String calculateDate(
            @P("基准日期，格式 yyyy-MM-dd") String baseDate,
            @P("数量，正整数") int amount,
            @P("单位：DAY（天）/ MONTH（月）/ YEAR（年）/ WORKDAY（工作日）") String unit,
            @P("方向：ADD（之后）/ SUB（之前），默认 ADD") String direction) {
        LocalDate base;
        try {
            base = LocalDate.parse(baseDate == null ? "" : baseDate.trim());
        } catch (DateTimeParseException e) {
            return "日期格式错误，请使用 yyyy-MM-dd，例如 2026-12-10。";
        }
        if (amount <= 0 || amount > 36500) {
            return "数量必须是 1~36500 之间的正整数。";
        }
        String u = unit == null ? "DAY" : unit.trim().toUpperCase(Locale.ROOT);
        boolean sub = direction != null && "SUB".equalsIgnoreCase(direction.trim());

        LocalDate result;
        String desc;
        switch (u) {
            case "MONTH" -> {
                result = sub ? base.minusMonths(amount) : base.plusMonths(amount);
                desc = (sub ? "减 " : "加 ") + amount + " 个月";
            }
            case "YEAR" -> {
                result = sub ? base.minusYears(amount) : base.plusYears(amount);
                desc = (sub ? "减 " : "加 ") + amount + " 年";
            }
            case "WORKDAY" -> {
                result = addWorkdays(base, amount, sub);
                desc = (sub ? "往前 " : "往后 ") + amount + " 个工作日";
            }
            default -> {
                result = sub ? base.minusDays(amount) : base.plusDays(amount);
                desc = (sub ? "减 " : "加 ") + amount + " 天";
            }
        }
        String weekday = switch (result.getDayOfWeek()) {
            case MONDAY -> "星期一";
            case TUESDAY -> "星期二";
            case WEDNESDAY -> "星期三";
            case THURSDAY -> "星期四";
            case FRIDAY -> "星期五";
            case SATURDAY -> "星期六";
            case SUNDAY -> "星期日";
        };
        return "基准日期：" + base + "\n"
                + "计算方式：" + desc + "\n"
                + "结果日期：" + result + "（" + weekday + "）\n"
                + ("WORKDAY".equals(u) ? "说明：工作日按周一至周五计算，未扣除法定节假日。\n" : "")
                + "提示：涉及诉讼期间请结合《民事诉讼法》关于期间起算与顺延的规定复核。";
    }

    private LocalDate addWorkdays(LocalDate base, int amount, boolean sub) {
        LocalDate d = base;
        int remaining = amount;
        int step = sub ? -1 : 1;
        while (remaining > 0) {
            d = d.plusDays(step);
            DayOfWeek w = d.getDayOfWeek();
            if (w != DayOfWeek.SATURDAY && w != DayOfWeek.SUNDAY) {
                remaining--;
            }
        }
        return d;
    }

    @Tool("计算利息或资金占用费：按本金、年利率、起止日期计算单利或复利。"
            + "适用于借款利息、逾期付款损失、资金占用费估算；违约金是否过高、是否超过 LPR 四倍需另行判断。")
    public String calculateInterest(
            @P("本金（元）") double principal,
            @P("年利率（百分数），如 3.85 表示 3.85%") double annualRatePercent,
            @P("起始日期 yyyy-MM-dd") String startDate,
            @P("截止日期 yyyy-MM-dd") String endDate,
            @P("计息方式：SIMPLE（单利）/ COMPOUND（复利），默认 SIMPLE") String mode) {
        if (principal <= 0) {
            return "本金必须大于 0。";
        }
        if (annualRatePercent < 0 || annualRatePercent > 100) {
            return "年利率应在 0~100 之间（百分数）。";
        }
        LocalDate start;
        LocalDate end;
        try {
            start = LocalDate.parse(startDate == null ? "" : startDate.trim());
            end = LocalDate.parse(endDate == null ? "" : endDate.trim());
        } catch (DateTimeParseException e) {
            return "日期格式错误，请使用 yyyy-MM-dd。";
        }
        long days = ChronoUnit.DAYS.between(start, end);
        if (days <= 0) {
            return "截止日期必须晚于起始日期。";
        }
        if (days > 36500) {
            return "计息天数过长（超过 100 年），请检查日期。";
        }
        double rate = annualRatePercent / 100.0;
        boolean compound = mode != null && "COMPOUND".equalsIgnoreCase(mode.trim());
        double interest = compound
                ? principal * (Math.pow(1 + rate / 365.0, days) - 1)
                : principal * rate * days / 365.0;
        double total = principal + interest;
        return String.format(Locale.ROOT,
                "本金：%.2f 元%n计息期间：%s 至 %s（%d 天）%n年利率：%.4f%%%n计息方式：%s%n"
                        + "利息：%.2f 元%n本息合计：%.2f 元%n"
                        + "说明：按 365 天/年折算；复利按日复利。是否超过司法保护上限（如 LPR 四倍）需另行判断。",
                principal, start, end, days, annualRatePercent,
                compound ? "复利" : "单利", interest, total);
    }

    private static String categoryLabel(String category) {
        if (category == null) {
            return "知识";
        }
        return switch (category) {
            case "CONTRACT_TEMPLATE" -> "合同模板";
            case "PRACTICE_NOTE" -> "办案笔记";
            case "POLICY" -> "制度/流程";
            case "LAW_COMPILATION" -> "法规汇编";
            default -> "其他";
        };
    }

    private static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    private static String string(Object value) {
        return value == null ? "" : value.toString();
    }
}
