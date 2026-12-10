package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.data.entity.law.ContractElement;
import com.zlh.aiagent.jpa.law.ContractInfoRepository;
import com.zlh.aiagent.service.law.ContractDiffService;
import com.zlh.aiagent.service.law.ContractElementService;
import com.zlh.aiagent.service.law.ContractRevisionService;
import com.zlh.aiagent.utils.TenantContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 合同智能增强：要素抽取、版本比对、修订建议稿。
 */
@RestController
@RequestMapping("/api/contract")
public class ContractIntelligenceController {

    @Autowired
    private ContractElementService elementService;

    @Autowired
    private ContractDiffService diffService;

    @Autowired
    private ContractRevisionService revisionService;

    @Autowired
    private ContractInfoRepository contractRepository;

    @GetMapping("/{id}/elements")
    public Map<String, Object> elements(@PathVariable Long id) {
        if (!accessible(id)) {
            return notFound(id);
        }
        List<ContractElement> list = elementService.list(id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("list", list);
        return result;
    }

    @PostMapping("/{id}/elements/extract")
    public Map<String, Object> extractElements(@PathVariable Long id) {
        if (!accessible(id)) {
            return notFound(id);
        }
        try {
            List<ContractElement> list = elementService.extract(id);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("list", list);
            return result;
        } catch (Exception e) {
            return Map.of("success", false, "message", e.getMessage() == null ? "要素抽取失败" : e.getMessage());
        }
    }

    @GetMapping("/{id}/versions")
    public Map<String, Object> versions(@PathVariable Long id) {
        if (!accessible(id)) {
            return notFound(id);
        }
        try {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("list", diffService.versions(id));
            return result;
        } catch (Exception e) {
            return Map.of("success", false, "message", e.getMessage() == null ? "查询版本失败" : e.getMessage());
        }
    }

    @PostMapping("/{id}/diff")
    public Map<String, Object> diff(@PathVariable Long id,
                                    @RequestParam(required = false) Long baseId) {
        if (!accessible(id) || (baseId != null && !accessible(baseId))) {
            return notFound(id);
        }
        try {
            return diffService.diff(id, baseId);
        } catch (Exception e) {
            return Map.of("success", false, "message", e.getMessage() == null ? "版本比对失败" : e.getMessage());
        }
    }

    @PostMapping("/{id}/revision-draft")
    public Map<String, Object> revisionDraft(@PathVariable Long id) {
        if (!accessible(id)) {
            return notFound(id);
        }
        try {
            return revisionService.generate(id);
        } catch (Exception e) {
            return Map.of("success", false, "message", e.getMessage() == null ? "生成修订稿失败" : e.getMessage());
        }
    }

    private boolean accessible(Long id) {
        return contractRepository.findByIdAndTenantId(id, TenantContext.current()).isPresent();
    }

    private static Map<String, Object> notFound(Long id) {
        return Map.of("success", false, "message", "审查记录不存在: " + id);
    }
}
