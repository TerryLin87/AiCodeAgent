package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.data.law.ConflictCheckRequest;
import com.zlh.aiagent.service.law.ConflictCheckService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/compliance")
public class ComplianceController {

    @Autowired
    private ConflictCheckService conflictCheckService;

    /**
     * 利益冲突检索（独立预检）。
     * 请求体：{@code {"checkedBy":"张三","parties":[{"partyName":"某某公司","role":"OPPOSING"}]}}
     */
    @PostMapping("/conflict-check")
    public Map<String, Object> conflictCheck(@RequestBody ConflictCheckRequest request) {
        try {
            String checkedBy = request == null ? null : request.getCheckedBy();
            Map<String, Object> result = new LinkedHashMap<>(conflictCheckService.check(
                    request == null ? null : request.getParties(),
                    request == null ? null : request.getCaseId(),
                    checkedBy == null || checkedBy.isBlank() ? "系统" : checkedBy));
            result.put("success", true);
            return result;
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }
}
