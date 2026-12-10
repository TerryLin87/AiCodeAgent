package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.data.entity.law.ContractReviewProfile;
import com.zlh.aiagent.service.law.ContractReviewProfileService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/contract/review-profiles")
public class ContractReviewProfileController {

    @Autowired
    private ContractReviewProfileService service;

    @GetMapping
    public List<ContractReviewProfile> list(@RequestParam(defaultValue = "false") boolean includeInactive) {
        return service.list(includeInactive);
    }

    @GetMapping("/{id}")
    public Object detail(@PathVariable Long id) {
        return service.get(id);
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody ContractReviewProfile request) {
        try {
            return service.save(null, request);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable Long id, @RequestBody ContractReviewProfile request) {
        try {
            return service.save(id, request);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id) {
        try {
            return service.deactivate(id);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @PostMapping("/init-defaults")
    public Map<String, Object> initDefaults() {
        return service.initDefaults();
    }
}
