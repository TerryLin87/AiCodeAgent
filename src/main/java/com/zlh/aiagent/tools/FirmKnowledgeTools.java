package com.zlh.aiagent.tools;

import com.zlh.aiagent.service.law.DraftService;
import com.zlh.aiagent.service.law.KnowledgeService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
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
