package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.service.law.ReviewTaskService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 异步合同审查任务：提交后立即返回 taskId，前端轮询进度。
 */
@RestController
@RequestMapping("/api/contract/review-tasks")
public class ReviewTaskController {

    @Autowired
    private ReviewTaskService reviewTaskService;

    @PostMapping
    public Map<String, Object> submit(@RequestBody Map<String, Object> body) {
        String filePath = body.get("filePath") == null ? null : body.get("filePath").toString();
        Long profileId = body.get("profileId") == null ? null : Long.valueOf(body.get("profileId").toString());
        Long caseId = body.get("caseId") == null ? null : Long.valueOf(body.get("caseId").toString());
        try {
            return reviewTaskService.submit(filePath, profileId, caseId);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @GetMapping("/{id}")
    public Object poll(@PathVariable Long id) {
        try {
            return reviewTaskService.poll(id);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }
}
