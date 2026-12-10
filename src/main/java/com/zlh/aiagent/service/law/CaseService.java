package com.zlh.aiagent.service.law;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zlh.aiagent.data.entity.law.CaseInfo;
import com.zlh.aiagent.data.entity.law.CaseParty;
import com.zlh.aiagent.data.entity.law.ClientInfo;
import com.zlh.aiagent.data.entity.law.ConflictCheck;
import com.zlh.aiagent.data.law.CaseIntakeRequest;
import com.zlh.aiagent.data.law.PartyInput;
import com.zlh.aiagent.jpa.law.CaseInfoRepository;
import com.zlh.aiagent.jpa.law.CasePartyRepository;
import com.zlh.aiagent.jpa.law.ClientInfoRepository;
import com.zlh.aiagent.jpa.law.ConflictCheckRepository;
import com.zlh.aiagent.utils.NameNormalizer;
import com.zlh.aiagent.utils.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
public class CaseService {

    private static final Set<String> STAGES = Set.of(
            "INTAKE", "FILING", "EVIDENCE", "DRAFTING", "PRETRIAL", "JUDGMENT", "ARCHIVED");

    @Autowired
    private CaseInfoRepository caseRepository;

    @Autowired
    private CasePartyRepository partyRepository;

    @Autowired
    private ClientInfoRepository clientRepository;

    @Autowired
    private ConflictCheckRepository conflictCheckRepository;

    @Autowired
    private ConflictCheckService conflictCheckService;

    @Autowired
    private ObjectMapper objectMapper;

    public Map<String, Object> list(int page, int size, String keyword, String caseType,
                                    String stage, String status, Long clientId) {
        int safePage = Math.max(0, page - 1);
        int safeSize = Math.min(Math.max(1, size), 100);
        Pageable pageable = PageRequest.of(safePage, safeSize,
                Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<CaseInfo> p = caseRepository.search(TenantContext.current(),
                blankToNull(keyword), blankToNull(caseType),
                blankToNull(stage), blankToNull(status), clientId, pageable);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", p.getTotalElements());
        result.put("page", page);
        result.put("size", safeSize);
        result.put("totalPages", p.getTotalPages());
        result.put("list", p.getContent());
        return result;
    }

    public Map<String, Object> detail(Long id) {
        CaseInfo caseInfo = caseRepository.findByIdAndTenantId(id, TenantContext.current()).orElse(null);
        if (caseInfo == null) {
            return null;
        }
        List<CaseParty> parties = partyRepository.findByCaseIdOrderByIdAsc(id);
        ConflictCheck latestCheck = conflictCheckRepository
                .findTopByCaseIdOrderByCheckedAtDesc(id).orElse(null);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("caseInfo", caseInfo);
        result.put("parties", parties);
        result.put("conflictCheck", latestCheck);
        if (latestCheck != null && latestCheck.getResultJson() != null) {
            try {
                result.put("conflictResult",
                        objectMapper.readValue(latestCheck.getResultJson(), Map.class));
            } catch (Exception e) {
                log.warn("冲突检索结果反序列化失败: caseId={}, msg={}", id, e.getMessage());
            }
        }
        return result;
    }

    @Transactional
    public Map<String, Object> intake(CaseIntakeRequest req) {
        if (req == null || isBlank(req.getCaseName())) {
            throw new IllegalArgumentException("案件名称不能为空");
        }
        if (isBlank(req.getCaseType())) {
            throw new IllegalArgumentException("案件类型不能为空");
        }

        String tenant = TenantContext.current();
        List<PartyInput> parties = new ArrayList<>();
        if (req.getParties() != null) {
            for (PartyInput party : req.getParties()) {
                if (party != null) {
                    parties.add(party);
                }
            }
        }

        ClientInfo client = null;
        if (req.getClientId() != null) {
            client = clientRepository.findByIdAndTenantId(req.getClientId(), tenant)
                    .orElseThrow(() -> new IllegalArgumentException("委托方客户不存在: " + req.getClientId()));
        }
        if (client == null && !isBlank(req.getClientName())) {
            client = clientRepository.findByNameAndTenantId(req.getClientName().trim(), tenant).orElse(null);
        }

        if (client != null) {
            req.setClientId(client.getId());
            if (isBlank(req.getClientName())) {
                req.setClientName(client.getName());
            }
            ensureClientParty(parties, client);
        }

        parties.removeIf(p -> isBlank(p.getPartyName()) && p.getClientId() == null);
        for (PartyInput party : parties) {
            fillPartyFromClient(party, tenant);
            party.setRole(normalizeRole(party.getRole()));
            if (isBlank(party.getPartyType())) {
                party.setPartyType("ENTERPRISE");
            }
        }
        parties.removeIf(p -> isBlank(p.getPartyName()));

        if (parties.stream().noneMatch(p -> "CLIENT".equals(normalizeRole(p.getRole())))) {
            throw new IllegalArgumentException("请选择委托方客户或填写委托方当事人");
        }

        Map<String, Object> check = conflictCheckService.check(
                parties, null, isBlank(req.getCheckedBy()) ? "系统" : req.getCheckedBy());
        String checkStatus = String.valueOf(check.get("status"));

        if ("HARD".equals(checkStatus)) {
            recordBlockedCheck(parties, check, req.getCheckedBy());
            throw new ConflictException("HARD_CONFLICT", "存在硬冲突，禁止立案", check);
        }
        if ("SOFT".equals(checkStatus) && !Boolean.TRUE.equals(req.getAcceptSoftConflict())) {
            throw new ConflictException("SOFT_CONFLICT", "存在软冲突，需确认后提交", check);
        }

        CaseInfo caseInfo = new CaseInfo();
        caseInfo.setTenantId(tenant);
        caseInfo.setCaseNo(generateCaseNo(tenant));
        caseInfo.setCaseName(req.getCaseName().trim());
        caseInfo.setCaseType(req.getCaseType().trim().toUpperCase(Locale.ROOT));
        caseInfo.setCause(trimToNull(req.getCause()));
        caseInfo.setClientId(req.getClientId());
        caseInfo.setClientName(isBlank(req.getClientName()) ? null : req.getClientName().trim());
        caseInfo.setCourt(trimToNull(req.getCourt()));
        caseInfo.setCaseAmount(req.getCaseAmount());
        caseInfo.setLeadUserId(req.getLeadUserId());
        caseInfo.setLeadUserName(trimToNull(req.getLeadUserName()));
        caseInfo.setDeptName(trimToNull(req.getDeptName()));
        caseInfo.setStage("FILING");
        caseInfo.setStatus("ACTIVE");
        caseInfo.setConflictStatus("SOFT".equals(checkStatus) ? "SOFT_PENDING" : "PASSED");
        caseInfo.setFilingDate(req.getFilingDate() == null ? LocalDate.now() : req.getFilingDate());
        caseInfo.setDescription(trimToNull(req.getDescription()));
        caseInfo.setCreatedAt(LocalDateTime.now());
        caseInfo.setUpdatedAt(LocalDateTime.now());
        CaseInfo saved = caseRepository.save(caseInfo);

        saveParties(saved.getId(), parties, tenant);
        saveConflictCheck(saved.getId(), parties, check, checkStatus, req.getCheckedBy());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("caseInfo", saved);
        result.put("conflictCheck", check);
        if ("SOFT".equals(checkStatus)) {
            result.put("warning", "存在软冲突，案件已标记为待豁免审批");
        }
        return result;
    }

    @Transactional
    public Map<String, Object> updateStage(Long id, String stage) {
        CaseInfo caseInfo = getCase(id);
        if (isBlank(stage) || !STAGES.contains(stage.trim().toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("非法案件阶段: " + stage);
        }
        String normalized = stage.trim().toUpperCase(Locale.ROOT);
        caseInfo.setStage(normalized);
        if ("ARCHIVED".equals(normalized)) {
            caseInfo.setStatus("CLOSED");
            caseInfo.setClosingDate(LocalDate.now());
        } else {
            caseInfo.setStatus("ACTIVE");
            caseInfo.setClosingDate(null);
        }
        caseInfo.setUpdatedAt(LocalDateTime.now());
        caseRepository.save(caseInfo);
        return detail(id);
    }

    @Transactional
    public Map<String, Object> recheckConflict(Long id, String checkedBy) {
        CaseInfo caseInfo = getCase(id);
        List<CaseParty> parties = partyRepository.findByCaseIdOrderByIdAsc(id);
        List<PartyInput> inputs = new ArrayList<>();
        for (CaseParty party : parties) {
            PartyInput input = new PartyInput();
            input.setClientId(party.getClientId());
            input.setPartyName(party.getPartyName());
            input.setRole(party.getRole());
            input.setPartyType(party.getPartyType());
            input.setCreditCode(party.getCreditCode());
            input.setLegalRepresentative(party.getLegalRepresentative());
            input.setIdNumber(party.getIdNumber());
            input.setContactPhone(party.getContactPhone());
            input.setRemark(party.getRemark());
            inputs.add(input);
        }

        Map<String, Object> check = conflictCheckService.check(
                inputs, id, isBlank(checkedBy) ? "系统" : checkedBy);
        String status = String.valueOf(check.get("status"));
        saveConflictCheck(id, inputs, check, status, checkedBy);

        caseInfo.setConflictStatus(mapCaseConflictStatus(status));
        caseInfo.setUpdatedAt(LocalDateTime.now());
        caseRepository.save(caseInfo);
        return check;
    }

    @Transactional
    public Map<String, Object> waiveConflict(Long id, String reason, String approver) {
        CaseInfo caseInfo = getCase(id);
        if (isBlank(reason)) {
            throw new IllegalArgumentException("豁免原因不能为空");
        }
        if (isBlank(approver)) {
            throw new IllegalArgumentException("审批人不能为空");
        }
        ConflictCheck latest = conflictCheckRepository.findTopByCaseIdOrderByCheckedAtDesc(id)
                .orElseThrow(() -> new IllegalArgumentException("请先进行冲突检索"));
        if (!"SOFT".equals(latest.getStatus())) {
            throw new IllegalArgumentException("仅软冲突可以申请豁免");
        }
        latest.setWaiverStatus("APPROVED");
        latest.setWaiverReason(reason.trim());
        latest.setWaiverApprover(approver.trim());
        latest.setWaiverTime(LocalDateTime.now());
        conflictCheckRepository.save(latest);

        caseInfo.setConflictStatus("WAIVED");
        caseInfo.setUpdatedAt(LocalDateTime.now());
        caseRepository.save(caseInfo);
        return detail(id);
    }

    private void ensureClientParty(List<PartyInput> parties, ClientInfo client) {
        PartyInput clientParty = parties.stream()
                .filter(p -> "CLIENT".equals(normalizeRole(p.getRole())))
                .findFirst()
                .orElse(null);
        if (clientParty == null) {
            clientParty = new PartyInput();
            clientParty.setRole("CLIENT");
            parties.add(clientParty);
        }
        clientParty.setClientId(client.getId());
        if (isBlank(clientParty.getPartyName())) {
            clientParty.setPartyName(client.getName());
        }
        if (isBlank(clientParty.getCreditCode())) {
            clientParty.setCreditCode(client.getCreditCode());
        }
        if (isBlank(clientParty.getLegalRepresentative())) {
            clientParty.setLegalRepresentative(client.getLegalRepresentative());
        }
        if (isBlank(clientParty.getPartyType())) {
            clientParty.setPartyType(client.getClientType());
        }
    }

    private void fillPartyFromClient(PartyInput party, String tenant) {
        if (party.getClientId() == null || !isBlank(party.getPartyName())) {
            return;
        }
        clientRepository.findByIdAndTenantId(party.getClientId(), tenant).ifPresent(client -> {
            party.setPartyName(client.getName());
            if (isBlank(party.getCreditCode())) {
                party.setCreditCode(client.getCreditCode());
            }
            if (isBlank(party.getLegalRepresentative())) {
                party.setLegalRepresentative(client.getLegalRepresentative());
            }
            if (isBlank(party.getPartyType())) {
                party.setPartyType(client.getClientType());
            }
        });
    }

    private void saveParties(Long caseId, List<PartyInput> parties, String tenant) {
        LocalDateTime now = LocalDateTime.now();
        for (PartyInput input : parties) {
            CaseParty party = new CaseParty();
            party.setCaseId(caseId);
            party.setClientId(input.getClientId());
            party.setPartyName(input.getPartyName().trim());
            party.setNormalizedName(NameNormalizer.normalize(input.getPartyName()));
            party.setRole(normalizeRole(input.getRole()));
            party.setPartyType(input.getPartyType());
            party.setCreditCode(trimToNull(input.getCreditCode()));
            party.setLegalRepresentative(trimToNull(input.getLegalRepresentative()));
            party.setIdNumber(trimToNull(input.getIdNumber()));
            party.setContactPhone(trimToNull(input.getContactPhone()));
            party.setRemark(trimToNull(input.getRemark()));
            party.setCreatedAt(now);
            if (party.getClientId() == null && "CLIENT".equals(party.getRole())) {
                clientRepository.findByNameAndTenantId(party.getPartyName(), tenant)
                        .ifPresent(client -> party.setClientId(client.getId()));
            }
            partyRepository.save(party);
        }
    }

    private void saveConflictCheck(Long caseId, List<PartyInput> parties,
                                   Map<String, Object> check, String status, String checkedBy) {
        ConflictCheck record = new ConflictCheck();
        record.setCaseId(caseId);
        record.setQueryNames(joinPartyNames(parties));
        record.setStatus(status);
        try {
            record.setResultJson(objectMapper.writeValueAsString(check));
        } catch (Exception e) {
            log.warn("冲突检索结果序列化失败: caseId={}, msg={}", caseId, e.getMessage());
        }
        record.setCheckedBy(isBlank(checkedBy) ? "系统" : checkedBy);
        record.setCheckedAt(LocalDateTime.now());
        record.setWaiverStatus("SOFT".equals(status) ? "PENDING" : "NONE");
        conflictCheckRepository.save(record);
    }

    /** 硬冲突被拦截时也留一条检索记录，便于复盘“谁在何时尝试立案”。 */
    private void recordBlockedCheck(List<PartyInput> parties, Map<String, Object> check, String checkedBy) {
        try {
            ConflictCheck record = new ConflictCheck();
            record.setCaseId(null);
            record.setQueryNames(joinPartyNames(parties));
            record.setStatus("HARD");
            record.setResultJson(objectMapper.writeValueAsString(check));
            record.setCheckedBy(isBlank(checkedBy) ? "系统" : checkedBy);
            record.setCheckedAt(LocalDateTime.now());
            record.setWaiverStatus("NONE");
            conflictCheckRepository.save(record);
        } catch (Exception e) {
            log.warn("硬冲突记录落库失败: {}", e.getMessage());
        }
    }

    private static String joinPartyNames(List<PartyInput> parties) {
        return parties.stream()
                .map(PartyInput::getPartyName)
                .filter(name -> !isBlank(name))
                .collect(Collectors.joining("、"));
    }

    private String generateCaseNo(String tenant) {
        String prefix = "CASE-" + LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE) + "-";
        long count = caseRepository.countByCaseNoStartingWithAndTenantId(prefix, tenant);
        return prefix + String.format("%04d", count + 1);
    }

    private CaseInfo getCase(Long id) {
        return caseRepository.findByIdAndTenantId(id, TenantContext.current())
                .orElseThrow(() -> new IllegalArgumentException("案件不存在: " + id));
    }

    private static String mapCaseConflictStatus(String checkStatus) {
        return switch (checkStatus) {
            case "HARD" -> "HARD";
            case "SOFT" -> "SOFT_PENDING";
            default -> "PASSED";
        };
    }

    private static String normalizeRole(String role) {
        if (isBlank(role)) {
            return "CLIENT";
        }
        String r = role.trim().toUpperCase(Locale.ROOT);
        return switch (r) {
            case "CLIENT", "OPPOSING", "RELATED" -> r;
            default -> "CLIENT";
        };
    }

    private static String blankToNull(String s) {
        return isBlank(s) ? null : s.trim();
    }

    private static String trimToNull(String s) {
        return isBlank(s) ? null : s.trim();
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
