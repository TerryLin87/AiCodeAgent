package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.data.entity.law.PlaybookRule;
import com.zlh.aiagent.jpa.law.PlaybookRuleRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/playbook")
public class PlaybookController {

    @Autowired
    private PlaybookRuleRepository repo;

    @GetMapping("/list")
    public List<PlaybookRule> list(@RequestParam(required = false) String contractType) {
        if (contractType == null || contractType.isBlank()) {
            return repo.findAll();
        }
        return repo.findByContractType(contractType);
    }

    @GetMapping("/{id}")
    public Object detail(@PathVariable Long id) {
        return repo.findById(id).orElse(null);
    }

    @PostMapping("/add")
    public Map<String, Object> add(@RequestBody PlaybookRule rule) {
        if (rule.getContractType() == null || rule.getClauseType() == null
                || rule.getStandardText() == null) {
            return Map.of("success", false, "message", "contractType / clauseType / standardText 不能为空");
        }
        // 稳定业务编号 + 初始版本（判据版本化的起点）
        if (rule.getRuleKey() == null || rule.getRuleKey().isBlank()) {
            rule.setRuleKey(rule.getContractType() + ":" + rule.getClauseType());
        }
        if (rule.getVersion() == null) {
            rule.setVersion(1);
        }
        PlaybookRule saved = repo.save(rule);
        return Map.of("success", true, "id", saved.getId(), "ruleKey", saved.getRuleKey(), "version", saved.getVersion());
    }

    @PutMapping("/update/{id}")
    public Map<String, Object> update(@PathVariable Long id, @RequestBody PlaybookRule rule) {
        PlaybookRule old = repo.findById(id).orElse(null);
        if (old == null) return Map.of("success", false, "message", "规则不存在");

        // 内容是否发生实质变化：变了就升版本（改规则即产生新判据，旧审查结果仍指向旧版本）
        boolean changed = false;
        if (rule.getContractType() != null && !rule.getContractType().equals(old.getContractType())) {
            old.setContractType(rule.getContractType());
            changed = true;
        }
        if (rule.getClauseType() != null && !rule.getClauseType().equals(old.getClauseType())) {
            old.setClauseType(rule.getClauseType());
            changed = true;
        }
        if (rule.getStandardText() != null && !rule.getStandardText().equals(old.getStandardText())) {
            old.setStandardText(rule.getStandardText());
            changed = true;
        }
        if (rule.getRiskWarning() != null && !rule.getRiskWarning().equals(old.getRiskWarning())) {
            old.setRiskWarning(rule.getRiskWarning());
            changed = true;
        }
        if (rule.getRiskLevel() != null && !rule.getRiskLevel().equals(old.getRiskLevel())) {
            old.setRiskLevel(rule.getRiskLevel());
            changed = true;
        }
        if (changed) {
            old.setVersion((old.getVersion() == null ? 1 : old.getVersion()) + 1);
        }
        // ruleKey 始终反映当前的“合同类型:条款类型”
        old.setRuleKey(old.getContractType() + ":" + old.getClauseType());
        repo.save(old);
        return Map.of("success", true, "version", old.getVersion());
    }

    @DeleteMapping("/delete/{id}")
    public Map<String, Object> delete(@PathVariable Long id) {
        if (!repo.existsById(id)) return Map.of("success", false, "message", "规则不存在");
        repo.deleteById(id);
        return Map.of("success", true);
    }
}