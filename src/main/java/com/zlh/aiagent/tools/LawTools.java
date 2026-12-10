package com.zlh.aiagent.tools;

import com.zlh.aiagent.data.law.RetrievedClause;
import com.zlh.aiagent.service.common.CitationStore;
import com.zlh.aiagent.service.law.LawRetrievalService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

@Slf4j
//@Component
@ConditionalOnProperty(name = "agent.domain.name", havingValue = "law")
public class LawTools {

    /** 召回条数与相似度阈值：与 /debug/law/search 的默认值保持一致 */
    private static final int DEFAULT_TOPK = 8;
    private static final double MIN_SCORE = 0.3;

    /** 与条文内容无关的提问用词，长尾查询导致空召回时剥离后重试 */
    private static final List<String> NOISE_WORDS = List.of(
            "什么时候生效", "什么时候", "生效日期", "施行日期", "生效时间", "施行时间",
            "何时", "生效", "施行", "日期", "时间");

    /**
     * ★ 核心新增：本次会话中真正检索到的合法法名白名单。
     * 使用 ThreadLocal 确保并发安全，在 CodeAgentLoopService 中提取并用于物理清洗大模型的幻觉。
     */
    public static final ThreadLocal<Set<String>> VALID_LAWS = ThreadLocal.withInitial(java.util.HashSet::new);

//    @Autowired
    private LawRetrievalService lawRetrievalService;

    /**
     * 复用通用引用缓存与 [ref:...] 标记。
     */
//    @Autowired
    private CitationStore citationStore;

    @Tool("查询相关法律法规。当需要审查合同条款是否合法、或需要引用法律依据时使用。"
            + "query 只填法规简称或核心法律概念（如“反跨境腐败法”“劳动合同试用期期限”“违约金上限”），"
            + "不要附加“什么时候生效”“生效日期”等与条文内容无关的词。"
            + "需要定位具体条文时，可直接写“法名 + 第X条”（如“刑事诉讼法 第二百九十一条”）。"
            + "返回结果自带效力状态（现行有效/已废止/尚未生效）与生效日期，引用时请一并说明。")
    public String findRelatedLaws(
            @P("查询词，如：劳动合同试用期期限、刑事诉讼法 第二百九十一条") String query) {

        log.info("Tool: findRelatedLaws, query={}", query);

        // 每次检索前，先清理旧的记录，防止多轮对话串味
        VALID_LAWS.get().clear();

        List<RetrievedClause> clauses =
                lawRetrievalService.searchClauses(query, DEFAULT_TOPK, MIN_SCORE);

        // 长尾查询（如“某法 生效日期”）会把查询向量带偏，导致空召回；剥离无关词后重试一次
        if (clauses.isEmpty()) {
            String cleaned = sanitizeQuery(query);
            if (!cleaned.isEmpty() && !cleaned.equals(query)) {
                log.info("首次检索为空，剥离提问用词后重试: {}", cleaned);
                clauses = lawRetrievalService.searchClauses(cleaned, DEFAULT_TOPK, MIN_SCORE);
            }
        }

        if (clauses.isEmpty()) {
            return "未找到相关的法律法规。";
        }

        // ★ 核心新增：收集合法法名到白名单
        for (RetrievedClause c : clauses) {
            if (c.getLawName() != null && !c.getLawName().isBlank()) {
                VALID_LAWS.get().add(c.getLawName().trim());
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("找到以下相关法律条款：\n\n");
        for (int i = 0; i < clauses.size(); i++) {
            RetrievedClause c = clauses.get(i);
            sb.append("【").append(i + 1).append("】")
                    .append(c.getLawName()).append(" ")
                    .append(c.getArticleNo() != null ? c.getArticleNo() : "");

            // 效力状态：律师必须一眼看出这条是否现行有效，不能把已废止条文当有效引用
            String status = validityLabel(c.getValidityStatus());
            if (status != null) {
                sb.append("【").append(status).append("】");
            }

            // 日期：按类型如实标注，是"施行日期"还是"通过日期"，不混为一谈
            if (c.getEffectiveDate() != null && !c.getEffectiveDate().isBlank()) {
                sb.append("（").append(dateTypeLabel(c.getEffectiveDateType()))
                        .append("：").append(c.getEffectiveDate()).append("）");
            }
            sb.append("\n");
            sb.append(c.getContent()).append("\n");
            if (c.getSourceUrl() != null && !c.getSourceUrl().isEmpty()) {
                sb.append("来源: ").append(c.getSourceUrl()).append("\n");
            }
            sb.append("\n");
        }

        // 追加 [ref:id1,id2] 标记，供 CodeAgentLoopService.extractCitations 还原成 Citation
        return sb + citationStore.registerAll(clauses);
    }

    /**
     * 剥离与条文内容无关的提问用词，保留法规名或法律概念本身。
     *
     * @param query 模型传入的原始查询词
     * @return 剥离后的查询词；全部被剥离时返回空串
     */
    private String sanitizeQuery(String query) {
        if (query == null || query.isBlank()) {
            return "";
        }
        String q = query;
        for (String w : NOISE_WORDS) {
            q = q.replace(w, " ");
        }
        return q.replaceAll("\\s+", " ").trim();
    }

    /**
     * 效力状态代码转中文标签。取不到值时返回 null，不臆造状态。
     */
    private String validityLabel(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code) {
            case "current" -> "现行有效";
            case "repealed" -> "已废止";
            case "pending" -> "尚未生效";
            default -> null;
        };
    }

    /**
     * 日期类型转中文标签。缺省按"生效日期"表述。
     */
    private String dateTypeLabel(String type) {
        if (type == null || type.isBlank()) {
            return "生效日期";
        }
        return switch (type) {
            case "施行" -> "施行日期";
            case "公布" -> "公布日期";
            case "修正" -> "最近修正";
            case "通过" -> "通过日期";
            default -> "生效日期";
        };
    }
}