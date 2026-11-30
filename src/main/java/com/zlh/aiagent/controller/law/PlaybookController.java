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
        PlaybookRule saved = repo.save(rule);
        return Map.of("success", true, "id", saved.getId());
    }

    @PutMapping("/update/{id}")
    public Map<String, Object> update(@PathVariable Long id, @RequestBody PlaybookRule rule) {
        PlaybookRule old = repo.findById(id).orElse(null);
        if (old == null) return Map.of("success", false, "message", "规则不存在");
        if (rule.getContractType() != null) old.setContractType(rule.getContractType());
        if (rule.getClauseType() != null) old.setClauseType(rule.getClauseType());
        if (rule.getStandardText() != null) old.setStandardText(rule.getStandardText());
        if (rule.getRiskWarning() != null) old.setRiskWarning(rule.getRiskWarning());
        if (rule.getRiskLevel() != null) old.setRiskLevel(rule.getRiskLevel());
        repo.save(old);
        return Map.of("success", true);
    }

    @DeleteMapping("/delete/{id}")
    public Map<String, Object> delete(@PathVariable Long id) {
        if (!repo.existsById(id)) return Map.of("success", false, "message", "规则不存在");
        repo.deleteById(id);
        return Map.of("success", true);
    }
}