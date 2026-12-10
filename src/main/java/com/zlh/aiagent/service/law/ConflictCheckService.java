package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.entity.law.CaseInfo;
import com.zlh.aiagent.data.entity.law.CaseParty;
import com.zlh.aiagent.data.entity.law.ClientAlias;
import com.zlh.aiagent.data.entity.law.ClientInfo;
import com.zlh.aiagent.data.law.PartyInput;
import com.zlh.aiagent.jpa.law.CaseInfoRepository;
import com.zlh.aiagent.jpa.law.CasePartyRepository;
import com.zlh.aiagent.jpa.law.ClientAliasRepository;
import com.zlh.aiagent.jpa.law.ClientInfoRepository;
import com.zlh.aiagent.utils.NameNormalizer;
import com.zlh.aiagent.utils.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 利益冲突检索：名称归一后做精确、别名、包含、编辑距离与信用代码比对。
 *
 * <p>判定口径（v1）：</p>
 * <ul>
 *   <li>拟作为委托方，但命中本所在其他在办案件中的对方 → 硬冲突；</li>
 *   <li>拟作为对方，但命中本所现有客户或在办案件委托方 → 硬冲突；</li>
 *   <li>关联方参与，或同名主体处于同侧 → 软冲突/提示；</li>
 *   <li>同一案件中委托方与对方为同一主体 → 硬冲突。</li>
 * </ul>
 */
@Slf4j
@Service
public class ConflictCheckService {

    private static final double FUZZY_THRESHOLD = 0.86;
    private static final int MIN_FUZZY_LENGTH = 4;

    @Autowired
    private ClientInfoRepository clientRepository;

    @Autowired
    private ClientAliasRepository aliasRepository;

    @Autowired
    private CasePartyRepository casePartyRepository;

    @Autowired
    private CaseInfoRepository caseInfoRepository;

    public Map<String, Object> check(List<PartyInput> inputs, Long excludeCaseId, String checkedBy) {
        if (inputs == null || inputs.isEmpty()) {
            throw new IllegalArgumentException("当事人不能为空");
        }

        // 利益冲突检索只在本租户内进行，避免跨所泄露客户与案件名称
        String tenant = TenantContext.current();
        List<ClientInfo> clients = clientRepository.findAllByTenantId(tenant);
        Map<Long, List<String>> clientNames = new HashMap<>();
        Set<Long> clientIds = new LinkedHashSet<>();
        for (ClientInfo client : clients) {
            List<String> names = new ArrayList<>();
            addIfNotBlank(names, client.getName());
            addIfNotBlank(names, client.getShortName());
            clientNames.put(client.getId(), names);
            clientIds.add(client.getId());
        }
        if (!clientIds.isEmpty()) {
            for (ClientAlias alias : aliasRepository.findByClientIdIn(clientIds)) {
                clientNames.computeIfAbsent(alias.getClientId(), k -> new ArrayList<>())
                        .add(alias.getAliasName());
            }
        }

        List<CaseInfo> activeCases = caseInfoRepository.findByTenantIdAndStatus(tenant, "ACTIVE");
        Set<Long> caseIds = new LinkedHashSet<>();
        Map<Long, CaseInfo> caseMap = new HashMap<>();
        for (CaseInfo c : activeCases) {
            caseIds.add(c.getId());
            caseMap.put(c.getId(), c);
        }
        List<CaseParty> existingParties = caseIds.isEmpty()
                ? List.of() : casePartyRepository.findByCaseIdIn(caseIds);

        List<Map<String, Object>> hits = new ArrayList<>();
        Set<String> hitKeys = new LinkedHashSet<>();

        for (PartyInput input : inputs) {
            if (input == null || isBlank(input.getPartyName())) {
                continue;
            }
            String queryName = input.getPartyName().trim();
            String queryNorm = NameNormalizer.normalize(queryName);
            String queryCore = NameNormalizer.core(queryNorm);
            if (queryNorm.isEmpty()) {
                continue;
            }
            String role = normalizeRole(input.getRole());

            // 1. 全所客户档案
            for (ClientInfo client : clients) {
                if ("CLIENT".equals(role) && input.getClientId() != null
                        && input.getClientId().equals(client.getId())) {
                    // 委托方本身就是该客户档案，不产生“已存在客户”的噪音提示
                    continue;
                }
                Match match = bestMatch(queryNorm, queryCore, input.getCreditCode(),
                        client.getCreditCode(), clientNames.get(client.getId()), client.getName());
                if (match == null) {
                    continue;
                }
                String level = levelForClient(role);
                if (level == null) {
                    continue;
                }
                Map<String, Object> hit = buildHit(level, "CLIENT", client.getId(), queryName, match,
                        null, null, null, null, client.getId(), noteForClient(level));
                addHit(hits, hitKeys, hit);
            }

            // 2. 其他在办案件的当事人
            for (CaseParty party : existingParties) {
                if (excludeCaseId != null && excludeCaseId.equals(party.getCaseId())) {
                    continue;
                }
                if (input.getClientId() != null && input.getClientId().equals(party.getClientId())) {
                    // 同一客户档案在历史案件中重复出现，不构成冲突，也不产生提示噪音
                    continue;
                }
                CaseInfo relatedCase = caseMap.get(party.getCaseId());
                if (relatedCase == null || !"ACTIVE".equalsIgnoreCase(relatedCase.getStatus())) {
                    continue;
                }
                Match match = bestMatch(queryNorm, queryCore, input.getCreditCode(),
                        party.getCreditCode(), List.of(party.getPartyName()), party.getPartyName());
                if (match == null) {
                    continue;
                }
                String level = levelForParty(role, party.getRole());
                if (level == null) {
                    continue;
                }
                Map<String, Object> hit = buildHit(level, "CASE_PARTY", party.getId(), queryName, match,
                        party.getRole(), relatedCase.getId(), relatedCase.getCaseNo(),
                        relatedCase.getCaseName(), party.getClientId(), noteForParty(level, role, party.getRole()));
                addHit(hits, hitKeys, hit);
            }
        }

        // 3. 同一请求内部：委托方与对方为同一主体
        for (int i = 0; i < inputs.size(); i++) {
            PartyInput a = inputs.get(i);
            if (a == null || isBlank(a.getPartyName())) {
                continue;
            }
            for (int j = i + 1; j < inputs.size(); j++) {
                PartyInput b = inputs.get(j);
                if (b == null || isBlank(b.getPartyName())) {
                    continue;
                }
                String aNorm = NameNormalizer.normalize(a.getPartyName());
                String bNorm = NameNormalizer.normalize(b.getPartyName());
                if (aNorm.isEmpty() || bNorm.isEmpty()) {
                    continue;
                }
                Match match = bestMatch(aNorm, NameNormalizer.core(aNorm), a.getCreditCode(),
                        b.getCreditCode(), List.of(b.getPartyName()), b.getPartyName());
                if (match == null) {
                    continue;
                }
                String aRole = normalizeRole(a.getRole());
                String bRole = normalizeRole(b.getRole());
                String level;
                if (("CLIENT".equals(aRole) && "OPPOSING".equals(bRole))
                        || ("OPPOSING".equals(aRole) && "CLIENT".equals(bRole))) {
                    level = "HARD";
                } else if ("RELATED".equals(aRole) || "RELATED".equals(bRole)) {
                    level = "SOFT";
                } else {
                    level = "INFO";
                }
                Map<String, Object> hit = buildHit(level, "REQUEST", null,
                        a.getPartyName().trim(), match, b.getRole(), null, null, null, null,
                        "同一案件中双方主体相同，请核对当事人信息");
                addHit(hits, hitKeys, hit);
            }
        }

        hits.sort(Comparator
                .comparingInt((Map<String, Object> h) -> levelOrder(String.valueOf(h.get("level"))))
                .thenComparing((h1, h2) -> Double.compare(scoreOf(h2), scoreOf(h1))));

        boolean hard = hits.stream().anyMatch(h -> "HARD".equals(h.get("level")));
        boolean soft = hits.stream().anyMatch(h -> "SOFT".equals(h.get("level")));
        String status = hard ? "HARD" : (soft ? "SOFT" : "PASSED");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", status);
        result.put("checkedBy", checkedBy);
        result.put("checkedAt", LocalDateTime.now());
        result.put("hardCount", countLevel(hits, "HARD"));
        result.put("softCount", countLevel(hits, "SOFT"));
        result.put("infoCount", countLevel(hits, "INFO"));
        result.put("parties", summarizeParties(inputs));
        result.put("hits", hits);

        log.info("[冲突检索] parties={}, hard={}, soft={}, info={}, checkedBy={}",
                inputs.size(), result.get("hardCount"), result.get("softCount"),
                result.get("infoCount"), checkedBy);
        return result;
    }

    private Map<String, Object> buildHit(String level, String source, Long sourceId,
                                         String queryName, Match match, String matchedRole,
                                         Long caseId, String caseNo, String caseName,
                                         Long clientId, String note) {
        Map<String, Object> hit = new LinkedHashMap<>();
        hit.put("level", level);
        hit.put("source", source);
        putIfNotNull(hit, "sourceId", sourceId);
        hit.put("queryName", queryName);
        hit.put("matchedName", match.matchedName);
        hit.put("relation", match.relation);
        hit.put("score", Math.round(match.score * 1000) / 1000.0);
        putIfNotNull(hit, "matchedRole", matchedRole);
        putIfNotNull(hit, "caseId", caseId);
        putIfNotNull(hit, "caseNo", caseNo);
        putIfNotNull(hit, "caseName", caseName);
        putIfNotNull(hit, "clientId", clientId);
        hit.put("note", note);
        return hit;
    }

    private void addHit(List<Map<String, Object>> hits, Set<String> keys, Map<String, Object> hit) {
        String key = hit.get("level") + "|" + hit.get("source") + "|" + hit.get("sourceId")
                + "|" + hit.get("queryName") + "|" + hit.get("matchedName")
                + "|" + hit.get("relation") + "|" + hit.get("caseId");
        if (keys.add(key)) {
            hits.add(hit);
        }
    }

    private Match bestMatch(String queryNorm, String queryCore, String queryCredit,
                            String candidateCredit, List<String> candidateNames, String displayName) {
        if (!isBlank(queryCredit) && !isBlank(candidateCredit)
                && queryCredit.trim().equalsIgnoreCase(candidateCredit.trim())) {
            return new Match(displayName, "CREDIT_CODE", 1.0);
        }
        if (candidateNames == null) {
            return null;
        }
        Match best = null;
        for (String candidateName : candidateNames) {
            if (isBlank(candidateName)) {
                continue;
            }
            String candidateNorm = NameNormalizer.normalize(candidateName);
            if (candidateNorm.isEmpty()) {
                continue;
            }
            String candidateCore = NameNormalizer.core(candidateNorm);
            String q = queryCore.length() >= 2 ? queryCore : queryNorm;
            String c = candidateCore.length() >= 2 ? candidateCore : candidateNorm;

            Match match = null;
            if (queryNorm.equals(candidateNorm)) {
                match = new Match(candidateName, "EXACT", 1.0);
            } else if (q.equals(c)) {
                match = new Match(candidateName, "CORE_EXACT", 0.98);
            } else {
                int minLength = Math.min(q.length(), c.length());
                if (minLength >= MIN_FUZZY_LENGTH && (q.contains(c) || c.contains(q))) {
                    double ratio = (double) minLength / Math.max(q.length(), c.length());
                    match = new Match(candidateName, "CONTAINS", Math.max(0.9, ratio));
                } else if (minLength >= MIN_FUZZY_LENGTH) {
                    double similarity = NameNormalizer.similarity(q, c);
                    if (similarity >= FUZZY_THRESHOLD) {
                        match = new Match(candidateName, "FUZZY", similarity);
                    }
                }
            }
            if (match != null && (best == null || match.score > best.score)) {
                best = match;
            }
        }
        return best;
    }

    private String levelForClient(String role) {
        return switch (role) {
            case "OPPOSING" -> "HARD";
            case "RELATED" -> "SOFT";
            default -> "INFO";
        };
    }

    private String levelForParty(String role, String existingRole) {
        String existing = normalizeRole(existingRole);
        if ("CLIENT".equals(role) && "OPPOSING".equals(existing)) {
            return "HARD";
        }
        if ("OPPOSING".equals(role) && "CLIENT".equals(existing)) {
            return "HARD";
        }
        if ("CLIENT".equals(role) && "CLIENT".equals(existing)) {
            return "INFO";
        }
        if ("OPPOSING".equals(role) && "OPPOSING".equals(existing)) {
            return null;
        }
        if ("RELATED".equals(role) || "RELATED".equals(existing)) {
            return "SOFT";
        }
        return null;
    }

    private String noteForClient(String level) {
        return switch (level) {
            case "HARD" -> "对方当事人已是本所客户，存在硬冲突";
            case "SOFT" -> "关联方命中本所客户档案，请人工核对";
            default -> "已存在客户档案，可直接关联，避免重复建档";
        };
    }

    private String noteForParty(String level, String role, String existingRole) {
        if ("HARD".equals(level)) {
            return "拟作为" + roleLabel(role) + "的主体，在其他在办案件中是本所" + roleLabel(existingRole);
        }
        if ("SOFT".equals(level)) {
            return "存在关联方或同侧主体命中，请人工核对是否构成冲突";
        }
        return "同名主体已在其他案件中出现";
    }

    private List<Map<String, Object>> summarizeParties(List<PartyInput> inputs) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (PartyInput input : inputs) {
            if (input == null || isBlank(input.getPartyName())) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("partyName", input.getPartyName().trim());
            item.put("role", normalizeRole(input.getRole()));
            item.put("partyType", input.getPartyType());
            putIfNotNull(item, "creditCode", input.getCreditCode());
            list.add(item);
        }
        return list;
    }

    private static int countLevel(List<Map<String, Object>> hits, String level) {
        return (int) hits.stream().filter(h -> level.equals(h.get("level"))).count();
    }

    private static int levelOrder(String level) {
        return switch (level) {
            case "HARD" -> 0;
            case "SOFT" -> 1;
            default -> 2;
        };
    }

    private static double scoreOf(Map<String, Object> hit) {
        Object score = hit.get("score");
        return score instanceof Number n ? n.doubleValue() : 0.0;
    }

    private static String normalizeRole(String role) {
        if (role == null || role.isBlank()) {
            return "CLIENT";
        }
        String r = role.trim().toUpperCase(Locale.ROOT);
        return switch (r) {
            case "CLIENT", "OPPOSING", "RELATED" -> r;
            default -> "CLIENT";
        };
    }

    private static String roleLabel(String role) {
        return switch (normalizeRole(role)) {
            case "OPPOSING" -> "对方";
            case "RELATED" -> "关联方";
            default -> "委托方";
        };
    }

    private static void addIfNotBlank(List<String> list, String value) {
        if (!isBlank(value)) {
            list.add(value);
        }
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static final class Match {
        private final String matchedName;
        private final String relation;
        private final double score;

        private Match(String matchedName, String relation, double score) {
            this.matchedName = matchedName;
            this.relation = relation;
            this.score = score;
        }
    }
}
