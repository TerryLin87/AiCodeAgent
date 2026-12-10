package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.entity.law.ContractReviewProfile;
import com.zlh.aiagent.jpa.law.ContractReviewProfileRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class ContractReviewProfileService {

    private static final Set<String> STANCES = Set.of("PARTY_A", "PARTY_B", "NEUTRAL");
    private static final Set<String> STRICTNESS = Set.of("LENIENT", "STANDARD", "STRICT");

    @Autowired
    private ContractReviewProfileRepository repository;

    public List<ContractReviewProfile> list(boolean includeInactive) {
        return includeInactive ? repository.findAllByOrderByIdAsc()
                : repository.findByActiveTrueOrderByIdAsc();
    }

    public ContractReviewProfile get(Long id) {
        return id == null ? null : repository.findById(id).orElse(null);
    }

    @Transactional
    public Map<String, Object> save(Long id, ContractReviewProfile req) {
        if (req == null || req.getName() == null || req.getName().isBlank()) {
            throw new IllegalArgumentException("方案名称不能为空");
        }
        String stance = normalize(req.getStance(), STANCES, "NEUTRAL");
        String strictness = normalize(req.getStrictness(), STRICTNESS, "STANDARD");
        ContractReviewProfile profile = id == null ? new ContractReviewProfile()
                : repository.findById(id).orElseThrow(() -> new IllegalArgumentException("审查方案不存在: " + id));
        profile.setName(req.getName().trim());
        profile.setStance(stance);
        profile.setStrictness(strictness);
        profile.setDescription(trim(req.getDescription()));
        profile.setPromptExtra(trim(req.getPromptExtra()));
        profile.setActive(req.getActive() == null ? Boolean.TRUE : req.getActive());
        if (profile.getCreatedAt() == null) {
            profile.setCreatedAt(LocalDateTime.now());
        }
        profile.setUpdatedAt(LocalDateTime.now());
        ContractReviewProfile saved = repository.save(profile);
        return Map.of("success", true, "id", saved.getId());
    }

    @Transactional
    public Map<String, Object> deactivate(Long id) {
        ContractReviewProfile profile = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("审查方案不存在: " + id));
        profile.setActive(false);
        profile.setUpdatedAt(LocalDateTime.now());
        repository.save(profile);
        return Map.of("success", true);
    }

    @Transactional
    public Map<String, Object> initDefaults() {
        long count = repository.count();
        if (count > 0) {
            return Map.of("success", true, "message", "审查方案已存在，跳过初始化");
        }
        repository.save(defaultProfile("甲方立场·严格审查", "PARTY_A", "STRICT",
                "代表甲方利益审查，对任何不利、模糊或缺失条款都提示。",
                "优先指出对甲方不利的付款、验收、违约、管辖条款；对等条款可正常提示，不主动放宽。"));
        repository.save(defaultProfile("乙方立场·严格审查", "PARTY_B", "STRICT",
                "代表乙方利益审查，对任何不利、模糊或缺失条款都提示。",
                "优先指出对乙方不利的付款、验收、违约、管辖条款；对等条款可正常提示，不主动放宽。"));
        repository.save(defaultProfile("中立·标准审查", "NEUTRAL", "STANDARD",
                "不偏向任何一方，按规则库与法条标准审查。",
                "保持中立，不因一方利益而调整风险等级。"));
        return Map.of("success", true, "message", "默认审查方案已创建");
    }

    /**
     * 渲染进审查提示词的立场块；方案为空时按中立标准审查。
     */
    public String buildPositionBlock(ContractReviewProfile profile) {
        String stance = profile == null ? "NEUTRAL" : normalize(profile.getStance(), STANCES, "NEUTRAL");
        String strictness = profile == null ? "STANDARD"
                : normalize(profile.getStrictness(), STRICTNESS, "STANDARD");

        StringBuilder sb = new StringBuilder();
        sb.append("【本次审查立场】\n");
        sb.append("- 立场：").append(stanceLabel(stance)).append("\n");
        sb.append("- 强度：").append(strictnessLabel(strictness)).append("\n");
        switch (stance) {
            case "PARTY_A" -> sb.append("- 要求：代表甲方利益，优先提示对甲方不利的条款；不要主动替乙方争取利益。\n");
            case "PARTY_B" -> sb.append("- 要求：代表乙方利益，优先提示对乙方不利的条款；不要主动替甲方争取利益。\n");
            default -> sb.append("- 要求：保持中立，不偏向任何一方。\n");
        }
        switch (strictness) {
            case "STRICT" -> sb.append("- 尺度：严格。对不利、模糊、缺失、可被单方解释的条款都应提示；宁可多报，不得漏报重大风险。\n");
            case "LENIENT" -> sb.append("- 尺度：宽松。仅提示重大风险与明显不对等条款，轻微问题可合并或省略。\n");
            default -> sb.append("- 尺度：标准。按规则库与法条清单逐条判断，不额外拔高或压低风险等级。\n");
        }
        if (profile != null && profile.getPromptExtra() != null && !profile.getPromptExtra().isBlank()) {
            sb.append("- 追加要求：").append(profile.getPromptExtra().trim()).append("\n");
        }
        return sb.toString();
    }

    public String labelOf(ContractReviewProfile profile) {
        if (profile == null) {
            return "中立 · 标准审查";
        }
        return stanceLabel(normalize(profile.getStance(), STANCES, "NEUTRAL"))
                + " · " + strictnessLabel(normalize(profile.getStrictness(), STRICTNESS, "STANDARD"));
    }

    private ContractReviewProfile defaultProfile(String name, String stance, String strictness,
                                                 String description, String extra) {
        ContractReviewProfile profile = new ContractReviewProfile();
        profile.setName(name);
        profile.setStance(stance);
        profile.setStrictness(strictness);
        profile.setDescription(description);
        profile.setPromptExtra(extra);
        profile.setActive(true);
        profile.setCreatedAt(LocalDateTime.now());
        profile.setUpdatedAt(LocalDateTime.now());
        return profile;
    }

    private static String normalize(String value, Set<String> allowed, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String v = value.trim().toUpperCase(Locale.ROOT);
        return allowed.contains(v) ? v : fallback;
    }

    private static String stanceLabel(String stance) {
        return switch (stance) {
            case "PARTY_A" -> "甲方";
            case "PARTY_B" -> "乙方";
            default -> "中立";
        };
    }

    private static String strictnessLabel(String strictness) {
        return switch (strictness) {
            case "STRICT" -> "严格审查";
            case "LENIENT" -> "宽松审查";
            default -> "标准审查";
        };
    }

    private static String trim(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
