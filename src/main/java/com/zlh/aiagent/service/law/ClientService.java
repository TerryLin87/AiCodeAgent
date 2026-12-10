package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.entity.law.ClientAlias;
import com.zlh.aiagent.data.entity.law.ClientInfo;
import com.zlh.aiagent.data.law.ClientRequest;
import com.zlh.aiagent.jpa.law.CaseInfoRepository;
import com.zlh.aiagent.jpa.law.ClientAliasRepository;
import com.zlh.aiagent.jpa.law.ClientInfoRepository;
import com.zlh.aiagent.utils.NameNormalizer;
import com.zlh.aiagent.utils.TenantContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class ClientService {

    @Autowired
    private ClientInfoRepository clientRepository;

    @Autowired
    private ClientAliasRepository aliasRepository;

    @Autowired
    private CaseInfoRepository caseInfoRepository;

    public Map<String, Object> list(int page, int size, String keyword,
                                    String clientType, String status) {
        int safePage = Math.max(0, page - 1);
        int safeSize = Math.min(Math.max(1, size), 100);
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by("name"));
        Page<ClientInfo> p = clientRepository.search(
                TenantContext.current(), blankToNull(keyword), blankToNull(clientType),
                blankToNull(status), pageable);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", p.getTotalElements());
        result.put("page", page);
        result.put("size", safeSize);
        result.put("totalPages", p.getTotalPages());
        result.put("list", p.getContent());
        return result;
    }

    public List<Map<String, Object>> search(String keyword) {
        Page<ClientInfo> p = clientRepository.search(
                TenantContext.current(), blankToNull(keyword), null, "ACTIVE",
                PageRequest.of(0, 20, Sort.by("name")));
        List<Map<String, Object>> list = new ArrayList<>();
        for (ClientInfo c : p.getContent()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", c.getId());
            item.put("name", c.getName());
            item.put("shortName", c.getShortName());
            item.put("clientType", c.getClientType());
            item.put("creditCode", c.getCreditCode());
            item.put("legalRepresentative", c.getLegalRepresentative());
            list.add(item);
        }
        return list;
    }

    public Map<String, Object> detail(Long id) {
        String tenant = TenantContext.current();
        ClientInfo client = clientRepository.findByIdAndTenantId(id, tenant).orElse(null);
        if (client == null) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("client", client);
        result.put("aliases", aliasRepository.findByClientId(id));
        result.put("caseCount", caseInfoRepository.countByClientIdAndTenantId(id, tenant));
        return result;
    }

    @Transactional
    public Map<String, Object> create(ClientRequest req) {
        if (req == null || isBlank(req.getName())) {
            throw new IllegalArgumentException("客户名称不能为空");
        }
        String tenant = TenantContext.current();
        clientRepository.findByNameAndTenantId(req.getName().trim(), tenant).ifPresent(c -> {
            throw new IllegalArgumentException("客户已存在：" + c.getName());
        });

        ClientInfo client = new ClientInfo();
        client.setTenantId(tenant);
        client.setName(req.getName().trim());
        applyFields(client, req);
        client.setStatus(isBlank(req.getStatus()) ? "ACTIVE" : req.getStatus());
        client.setCreatedAt(LocalDateTime.now());
        client.setUpdatedAt(LocalDateTime.now());
        ClientInfo saved = clientRepository.save(client);
        saveAliases(saved.getId(), saved.getShortName(), req.getAliases());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("id", saved.getId());
        return result;
    }

    @Transactional
    public Map<String, Object> update(Long id, ClientRequest req) {
        ClientInfo client = clientRepository.findByIdAndTenantId(id, TenantContext.current())
                .orElseThrow(() -> new IllegalArgumentException("客户不存在: " + id));
        if (req.getName() != null) {
            if (isBlank(req.getName())) {
                throw new IllegalArgumentException("客户名称不能为空");
            }
            client.setName(req.getName().trim());
        }
        applyFields(client, req);
        if (req.getStatus() != null) {
            client.setStatus(req.getStatus());
        }
        client.setUpdatedAt(LocalDateTime.now());
        ClientInfo saved = clientRepository.save(client);

        aliasRepository.deleteByClientId(saved.getId());
        saveAliases(saved.getId(), saved.getShortName(), req.getAliases());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        return result;
    }

    @Transactional
    public Map<String, Object> deactivate(Long id) {
        ClientInfo client = clientRepository.findByIdAndTenantId(id, TenantContext.current())
                .orElseThrow(() -> new IllegalArgumentException("客户不存在: " + id));
        client.setStatus("INACTIVE");
        client.setUpdatedAt(LocalDateTime.now());
        clientRepository.save(client);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        return result;
    }

    private void applyFields(ClientInfo client, ClientRequest req) {
        client.setShortName(trimToNull(req.getShortName()));
        client.setClientType(isBlank(req.getClientType()) ? "ENTERPRISE" : req.getClientType());
        client.setCreditCode(trimToNull(req.getCreditCode()));
        client.setLegalRepresentative(trimToNull(req.getLegalRepresentative()));
        client.setContactName(trimToNull(req.getContactName()));
        client.setContactPhone(trimToNull(req.getContactPhone()));
        client.setAddress(trimToNull(req.getAddress()));
        client.setOwnerDept(trimToNull(req.getOwnerDept()));
        client.setOwnerUser(trimToNull(req.getOwnerUser()));
        client.setRemark(trimToNull(req.getRemark()));
    }

    private void saveAliases(Long clientId, String shortName, List<String> aliases) {
        Set<String> names = new LinkedHashSet<>();
        if (!isBlank(shortName)) {
            names.add(shortName.trim());
        }
        if (aliases != null) {
            for (String alias : aliases) {
                if (!isBlank(alias)) {
                    names.add(alias.trim());
                }
            }
        }
        Set<String> seen = new LinkedHashSet<>();
        LocalDateTime now = LocalDateTime.now();
        for (String name : names) {
            String normalized = NameNormalizer.normalize(name);
            if (normalized.isEmpty() || !seen.add(normalized)) {
                continue;
            }
            ClientAlias alias = new ClientAlias();
            alias.setClientId(clientId);
            alias.setAliasName(name);
            alias.setNormalizedName(normalized);
            alias.setAliasType(name.equals(shortName) ? "SHORT" : "OTHER");
            alias.setCreatedAt(now);
            aliasRepository.save(alias);
        }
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
