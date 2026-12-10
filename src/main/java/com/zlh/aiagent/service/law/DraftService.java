package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.entity.law.CaseInfo;
import com.zlh.aiagent.data.entity.law.CaseParty;
import com.zlh.aiagent.data.entity.law.DraftDoc;
import com.zlh.aiagent.enums.CallType;
import com.zlh.aiagent.jpa.law.CaseInfoRepository;
import com.zlh.aiagent.jpa.law.CasePartyRepository;
import com.zlh.aiagent.jpa.law.DraftDocRepository;
import com.zlh.aiagent.model.DeepSeekModel;
import com.zlh.aiagent.utils.TenantContext;
import com.zlh.aiagent.utils.UserContext;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文书起草：模板 + 案件上下文 → 大模型生成 → 律师编辑 → 导出 Word。
 * 所有读写按租户隔离；生成结果落库后由律师人工复核，不自动对外发送。
 */
@Slf4j
@Service
public class DraftService {

    record Template(String type, String label, String outline) {
    }

    private static final List<Template> TEMPLATES = List.of(
            new Template("CIVIL_COMPLAINT", "民事起诉状",
                    "当事人信息、诉讼请求、事实与理由、证据清单、致送法院"),
            new Template("DEFENSE_STATEMENT", "民事答辩状",
                    "答辩人信息、答辩意见、事实与理由、证据清单、致送法院"),
            new Template("LAWYER_LETTER", "律师函",
                    "发函方与收函方信息、委托关系说明、事实陈述、法律意见、要求事项、结尾与落款"),
            new Template("LEGAL_OPINION", "法律意见书",
                    "委托事项、事实摘要、法律分析、结论意见、风险提示、落款"));

    @Autowired
    private DraftDocRepository draftRepository;

    @Autowired
    private CaseInfoRepository caseRepository;

    @Autowired
    private CasePartyRepository partyRepository;

    @Autowired
    private ContractDocumentClient documentClient;

    @Autowired
    @Qualifier("DeepSeekModel")
    private DeepSeekModel deepSeekModel;

    public List<Map<String, Object>> templates() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Template t : TEMPLATES) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", t.type());
            item.put("label", t.label());
            item.put("outline", t.outline());
            list.add(item);
        }
        return list;
    }

    public Map<String, Object> generate(Map<String, Object> body) {
        String type = str(body.get("templateType"));
        Template template = template(type);
        String tenant = TenantContext.current();

        Long caseId = body.get("caseId") == null ? null : Long.valueOf(body.get("caseId").toString());
        CaseInfo info = null;
        List<CaseParty> parties = List.of();
        if (caseId != null) {
            info = caseRepository.findByIdAndTenantId(caseId, tenant)
                    .orElseThrow(() -> new IllegalArgumentException("案件不存在: " + caseId));
            parties = partyRepository.findByCaseIdOrderByIdAsc(caseId);
        }

        String prompt = buildPrompt(template, info, parties, str(body.get("instructions")));
        ChatResponse response = deepSeekModel.doChat(ChatRequest.builder()
                .messages(List.of(UserMessage.from(prompt)))
                .build(), CallType.MAIN_CHAT, null);
        String content = response.aiMessage() == null ? null : response.aiMessage().text();
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("生成失败：模型返回为空，请重试");
        }

        String caseName = info == null ? null : info.getCaseName();
        DraftDoc doc = new DraftDoc();
        doc.setTenantId(tenant);
        doc.setCaseId(caseId);
        doc.setCaseName(caseName);
        doc.setTemplateType(template.type());
        doc.setTitle(template.label() + (caseName == null ? "" : "（" + caseName + "）"));
        doc.setContent(content.trim());
        doc.setStatus("DRAFT");
        doc.setCreatedBy(UserContext.getUsername());
        doc.setCreatedAt(LocalDateTime.now());
        doc.setUpdatedAt(LocalDateTime.now());
        draftRepository.save(doc);
        log.info("文书生成完成: draftId={}, template={}, caseId={}, chars={}",
                doc.getId(), template.type(), caseId, doc.getContent().length());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("id", doc.getId());
        result.put("title", doc.getTitle());
        result.put("templateType", template.type());
        result.put("caseId", caseId);
        result.put("caseName", caseName);
        result.put("content", doc.getContent());
        return result;
    }

    public Map<String, Object> list(int page, int size, String keyword) {
        int safePage = Math.max(0, page - 1);
        int safeSize = Math.min(Math.max(1, size), 100);
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "id"));
        Page<DraftDoc> p = draftRepository.search(
                TenantContext.current(), isBlank(keyword) ? null : keyword.trim(), pageable);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", p.getTotalElements());
        result.put("page", page);
        result.put("size", safeSize);
        result.put("totalPages", p.getTotalPages());
        result.put("list", p.getContent());
        return result;
    }

    public DraftDoc detail(Long id) {
        return requireDoc(id);
    }

    public DraftDoc update(Long id, Map<String, Object> body) {
        DraftDoc doc = requireDoc(id);
        String title = str(body.get("title"));
        String content = str(body.get("content"));
        if (!isBlank(title)) {
            doc.setTitle(title.trim());
        }
        if (!isBlank(content)) {
            doc.setContent(content);
        }
        doc.setUpdatedAt(LocalDateTime.now());
        return draftRepository.save(doc);
    }

    public Map<String, Object> delete(Long id) {
        DraftDoc doc = requireDoc(id);
        draftRepository.delete(doc);
        return Map.of("success", true);
    }

    public Map<String, Object> export(Long id) {
        DraftDoc doc = requireDoc(id);
        if (isBlank(doc.getContent())) {
            throw new IllegalArgumentException("文书内容为空，无法导出");
        }
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        String fileName = safeFileName(doc.getTitle()) + "_" + timestamp + ".docx";
        documentClient.exportWord(fileName, doc.getContent());
        doc.setFileName(fileName);
        doc.setUpdatedAt(LocalDateTime.now());
        draftRepository.save(doc);
        return Map.of("success", true, "fileName", fileName);
    }

    public Map<String, Object> download(Long id) {
        DraftDoc doc = requireDoc(id);
        if (isBlank(doc.getFileName())) {
            throw new IllegalArgumentException("尚未导出，请先导出 Word");
        }
        byte[] bytes = documentClient.downloadBytes(doc.getFileName());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("fileName", doc.getFileName());
        result.put("bytes", bytes);
        return result;
    }

    // ==================== 私有工具 ====================

    private DraftDoc requireDoc(Long id) {
        return draftRepository.findByIdAndTenantId(id, TenantContext.current())
                .orElseThrow(() -> new IllegalArgumentException("文书不存在: " + id));
    }

    private Template template(String type) {
        if (isBlank(type)) {
            throw new IllegalArgumentException("文书类型不能为空");
        }
        String normalized = type.trim().toUpperCase();
        return TEMPLATES.stream()
                .filter(t -> t.type().equals(normalized))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未知文书类型: " + type));
    }

    private String buildPrompt(Template template, CaseInfo info, List<CaseParty> parties, String instructions) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是一名中国执业律师，请以律所规范起草一份《").append(template.label()).append("》。\n");
        sb.append("输出要求：\n");
        sb.append("1. 只输出文书正文，不要任何解释或客套话；使用 Markdown：一级标题用 \"# \"，章节用 \"## \"，列表用 \"- \"。\n");
        sb.append("2. 按以下章节组织：").append(template.outline()).append("。\n");
        sb.append("3. 不得编造身份证号、统一社会信用代码、案号等无法核实的编号，缺项用【待补充】占位。\n");
        sb.append("4. 语言严谨书面，符合中国法院/仲裁机构文书习惯。\n\n");

        if (info != null) {
            sb.append("案件信息：\n");
            sb.append("- 案件名称：").append(nullSafe(info.getCaseName())).append("\n");
            sb.append("- 案号：").append(nullSafe(info.getCaseNo())).append("\n");
            sb.append("- 案由：").append(nullSafe(info.getCause())).append("\n");
            sb.append("- 案件类型：").append(nullSafe(info.getCaseType())).append("\n");
            sb.append("- 受理法院/机构：").append(nullSafe(info.getCourt())).append("\n");
            sb.append("- 标的金额：").append(info.getCaseAmount() == null ? "未提供" : info.getCaseAmount().toPlainString()).append("\n");
            sb.append("- 委托方：").append(nullSafe(info.getClientName())).append("\n");
            sb.append("- 当前阶段：").append(nullSafe(info.getStage())).append("\n");
            if (!isBlank(info.getDescription())) {
                sb.append("- 案情摘要：").append(info.getDescription().trim()).append("\n");
            }
            if (parties != null && !parties.isEmpty()) {
                sb.append("- 当事人：\n");
                for (CaseParty party : parties) {
                    sb.append("  - ").append(roleLabel(party.getRole())).append("：")
                            .append(nullSafe(party.getPartyName()));
                    if (!isBlank(party.getLegalRepresentative())) {
                        sb.append("（法定代表人：").append(party.getLegalRepresentative()).append("）");
                    }
                    sb.append("\n");
                }
            }
            sb.append("\n");
        } else {
            sb.append("本案尚未关联案件档案，请根据补充要求中的信息起草，缺失要素用【待补充】占位。\n\n");
        }

        sb.append("补充要求：");
        sb.append(isBlank(instructions) ? "无" : instructions.trim());
        sb.append("\n\n请直接输出文书正文。");
        return sb.toString();
    }

    private static String roleLabel(String role) {
        if (role == null) {
            return "当事人";
        }
        return switch (role.trim().toUpperCase()) {
            case "CLIENT" -> "委托方";
            case "OPPOSING" -> "对方";
            case "RELATED" -> "关联方";
            default -> role;
        };
    }

    /** Word 文件名去掉路径分隔符等非法字符，避免 agentmcp 拒收 */
    private static String safeFileName(String title) {
        String base = isBlank(title) ? "文书" : title.trim();
        base = base.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        if (base.length() > 80) {
            base = base.substring(0, 80);
        }
        return base;
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }

    private static String nullSafe(String value) {
        return isBlank(value) ? "未提供" : value.trim();
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
