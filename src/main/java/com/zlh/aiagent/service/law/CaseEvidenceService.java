package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.entity.law.CaseEvidence;
import com.zlh.aiagent.jpa.law.CaseEvidenceRepository;
import com.zlh.aiagent.jpa.law.CaseInfoRepository;
import com.zlh.aiagent.utils.TenantContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 证据清单：书证/物证等条目的登记、编辑与提交状态维护。
 */
@Service
public class CaseEvidenceService {

    private static final Set<String> TYPES = Set.of(
            "DOCUMENT", "PHYSICAL", "WITNESS", "AUDIO_VIDEO", "ELECTRONIC",
            "APPRAISAL", "INSPECTION", "PARTY_STATEMENT", "OTHER");
    private static final Set<String> ORIGINAL_FLAGS = Set.of("ORIGINAL", "COPY");

    @Autowired
    private CaseEvidenceRepository evidenceRepository;

    @Autowired
    private CaseInfoRepository caseRepository;

    @Transactional
    public CaseEvidence create(Long caseId, Map<String, Object> body) {
        requireCase(caseId);
        Map<String, Object> req = body == null ? Map.of() : body;

        CaseEvidence evidence = new CaseEvidence();
        evidence.setCaseId(caseId);
        apply(evidence, req, true);

        Integer requestedSeq = parsePositive(req.get("seqNo"), "序号应为正整数");
        if (requestedSeq != null) {
            evidence.setSeqNo(requestedSeq);
        } else {
            Integer max = evidenceRepository.maxSeqNo(caseId);
            evidence.setSeqNo((max == null ? 0 : max) + 1);
        }

        LocalDateTime now = LocalDateTime.now();
        evidence.setCreatedAt(now);
        evidence.setUpdatedAt(now);
        return evidenceRepository.save(evidence);
    }

    @Transactional
    public CaseEvidence update(Long caseId, Long evidenceId, Map<String, Object> body) {
        CaseEvidence evidence = requireEvidence(caseId, evidenceId);
        Map<String, Object> req = body == null ? Map.of() : body;
        apply(evidence, req, false);
        if (req.containsKey("seqNo")) {
            Integer seq = parsePositive(req.get("seqNo"), "序号应为正整数");
            if (seq == null) {
                throw new IllegalArgumentException("序号应为正整数");
            }
            evidence.setSeqNo(seq);
        }
        evidence.setUpdatedAt(LocalDateTime.now());
        return evidenceRepository.save(evidence);
    }

    @Transactional
    public void delete(Long caseId, Long evidenceId) {
        evidenceRepository.delete(requireEvidence(caseId, evidenceId));
    }

    private void apply(CaseEvidence evidence, Map<String, Object> body, boolean creating) {
        if (creating || body.containsKey("name")) {
            String name = text(body.get("name"));
            if (name == null || name.trim().isEmpty()) {
                throw new IllegalArgumentException("证据名称不能为空");
            }
            evidence.setName(name.trim());
        }
        if (creating || body.containsKey("evidenceType")) {
            evidence.setEvidenceType(normalize(body.get("evidenceType"), TYPES,
                    "DOCUMENT", "非法证据类型"));
        }
        if (body.containsKey("provingPurpose")) {
            evidence.setProvingPurpose(trimToNull(text(body.get("provingPurpose"))));
        }
        if (body.containsKey("source")) {
            evidence.setSource(trimToNull(text(body.get("source"))));
        }
        if (body.containsKey("pages")) {
            evidence.setPages(parseNonNegative(body.get("pages"), "页数应为非负整数"));
        }
        if (body.containsKey("copies")) {
            evidence.setCopies(parseNonNegative(body.get("copies"), "份数应为非负整数"));
        }
        if (creating || body.containsKey("originalFlag")) {
            evidence.setOriginalFlag(normalize(body.get("originalFlag"), ORIGINAL_FLAGS,
                    "COPY", "原件/复印件取值非法"));
        }
        if (creating || body.containsKey("submitted")) {
            evidence.setSubmitted(parseBoolean(body.get("submitted"), false));
        }
        if (body.containsKey("note")) {
            evidence.setNote(trimToNull(text(body.get("note"))));
        }
    }

    private CaseEvidence requireEvidence(Long caseId, Long evidenceId) {
        requireCase(caseId);
        CaseEvidence evidence = evidenceRepository.findById(evidenceId)
                .orElseThrow(() -> new IllegalArgumentException("证据不存在: " + evidenceId));
        if (!Objects.equals(caseId, evidence.getCaseId())) {
            throw new IllegalArgumentException("证据不属于该案件");
        }
        return evidence;
    }

    private void requireCase(Long caseId) {
        if (caseId == null
                || caseRepository.findByIdAndTenantId(caseId, TenantContext.current()).isEmpty()) {
            throw new IllegalArgumentException("案件不存在: " + caseId);
        }
    }

    private static String normalize(Object value, Set<String> allowed,
                                    String defaultValue, String errorMessage) {
        String normalized = text(value);
        normalized = normalized == null ? "" : normalized.trim().toUpperCase(Locale.ROOT);
        if (normalized.isEmpty() && defaultValue != null) {
            return defaultValue;
        }
        if (!allowed.contains(normalized)) {
            throw new IllegalArgumentException(errorMessage + ": " + value);
        }
        return normalized;
    }

    private static Integer parsePositive(Object value, String errorMessage) {
        if (value == null) {
            return null;
        }
        String raw = String.valueOf(value).trim();
        if (raw.isEmpty()) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(raw);
            if (parsed < 1) {
                throw new IllegalArgumentException(errorMessage);
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(errorMessage);
        }
    }

    private static Integer parseNonNegative(Object value, String errorMessage) {
        String raw = text(value);
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed < 0) {
                throw new IllegalArgumentException(errorMessage);
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(errorMessage);
        }
    }

    private static boolean parseBoolean(Object value, boolean defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        String raw = String.valueOf(value).trim().toLowerCase(Locale.ROOT);
        if (raw.isEmpty()) {
            return defaultValue;
        }
        return "true".equals(raw) || "1".equals(raw) || "yes".equals(raw);
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String trimToNull(String value) {
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }
}
