package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.entity.law.ContractInfo;
import com.zlh.aiagent.data.entity.law.RiskItem;
import com.zlh.aiagent.jpa.law.ContractInfoRepository;
import com.zlh.aiagent.jpa.law.RiskItemRepository;
import com.zlh.aiagent.utils.TenantContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 合同修订建议稿：把风险清单按“原条款 → 建议修订”导出为 Word 对照稿。
 *
 * <p>v1 不做 Word 修订痕迹（track changes），输出的是逐条对照稿；
 * 文件头明确标注 AI 辅助生成、需律师复核。</p>
 */
@Service
public class ContractRevisionService {

    @Autowired
    private ContractInfoRepository contractInfoRepository;

    @Autowired
    private RiskItemRepository riskItemRepository;

    @Autowired
    private ContractDocumentClient documentClient;

    public Map<String, Object> generate(Long contractId) {
        ContractInfo info = contractInfoRepository.findByIdAndTenantId(contractId, TenantContext.current())
                .orElseThrow(() -> new IllegalArgumentException("审查记录不存在: " + contractId));
        List<RiskItem> risks = riskItemRepository.findByContractIdOrdered(contractId);

        String content = buildContent(info, risks);
        String base = info.getOriginalFileName();
        if (base == null || base.isBlank()) {
            base = fileName(info.getFilePath());
        }
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            base = base.substring(0, dot);
        }
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        String fileName = base + "_修订建议稿_" + timestamp + ".docx";
        documentClient.exportWord(fileName, content);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("fileName", fileName);
        result.put("riskCount", risks == null ? 0 : risks.size());
        return result;
    }

    private String buildContent(ContractInfo info, List<RiskItem> risks) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 合同修订建议稿\n\n");
        sb.append("本稿由 AI 辅助生成，须经承办律师逐条复核后方可对外使用。\n\n");
        sb.append("- 合同文件：").append(nullSafe(info.getOriginalFileName(), info.getFilePath())).append("\n");
        sb.append("- 审查时间：").append(info.getReviewTime() == null ? "-" : info.getReviewTime().toString().replace('T', ' ')).append("\n");
        sb.append("- 审查方案：").append(nullSafe(info.getReviewProfileName(), "中立 · 标准审查")).append("\n\n");

        sb.append("## 修订说明\n\n");
        if (risks == null || risks.isEmpty()) {
            sb.append("本次审查未发现需要修订的风险项。\n");
            return sb.toString();
        }
        sb.append("共发现 ").append(risks.size()).append(" 项风险，以下逐条列明原条款与建议修订文本，供律师修改合同使用。\n\n");
        sb.append("## 逐条修订建议\n\n");
        int index = 1;
        for (RiskItem risk : risks) {
            sb.append("### ").append(index++).append(". ")
                    .append(nullSafe(risk.getTitle(), "未命名风险"))
                    .append("（").append(levelLabel(risk.getRiskLevel())).append("）\n\n");
            if (notBlank(risk.getOriginalClause())) {
                sb.append("- 原条款：").append(oneLine(risk.getOriginalClause())).append("\n");
            }
            if (notBlank(risk.getStandardRequirement())) {
                sb.append("- 标准要求：").append(oneLine(risk.getStandardRequirement())).append("\n");
            }
            if (notBlank(risk.getSuggestion())) {
                sb.append("- 建议修订：").append(oneLine(risk.getSuggestion())).append("\n");
            }
            String basis = stripRef(risk.getLegalBasis());
            if (notBlank(basis)) {
                sb.append("- 法律依据：").append(oneLine(basis)).append("\n");
            }
            sb.append("\n");
        }
        sb.append("---\n*注：以上修订建议仅供参考，最终文本须由承办律师结合交易背景确认。*\n");
        return sb.toString();
    }

    private static String levelLabel(String level) {
        return switch (level == null ? "" : level.toUpperCase()) {
            case "HIGH" -> "高风险";
            case "MEDIUM" -> "中风险";
            case "LOW" -> "低风险";
            default -> "风险";
        };
    }

    private static String stripRef(String text) {
        if (text == null) {
            return null;
        }
        return text.replaceAll("\\[ref:[^\\]]+\\]", "").replaceAll("\\[ref.*$", "").trim();
    }

    private static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    private static String nullSafe(String value, String fallback) {
        return notBlank(value) ? value : (fallback == null ? "-" : fallback);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String fileName(String path) {
        if (path == null) {
            return "合同";
        }
        String name = path;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        return name;
    }
}
