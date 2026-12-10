package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.data.entity.law.CaseFile;
import com.zlh.aiagent.data.law.CaseIntakeRequest;
import com.zlh.aiagent.service.law.CaseEvidenceService;
import com.zlh.aiagent.service.law.CaseFileService;
import com.zlh.aiagent.service.law.CaseService;
import com.zlh.aiagent.service.law.CaseWorkspaceService;
import com.zlh.aiagent.service.law.ConflictException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/case")
public class CaseController {

    @Autowired
    private CaseService caseService;

    @Autowired
    private CaseWorkspaceService caseWorkspaceService;

    @Autowired
    private CaseFileService caseFileService;

    @Autowired
    private CaseEvidenceService caseEvidenceService;

    @GetMapping("/list")
    public Map<String, Object> list(@RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "20") int size,
                                    @RequestParam(required = false) String keyword,
                                    @RequestParam(required = false) String caseType,
                                    @RequestParam(required = false) String stage,
                                    @RequestParam(required = false) String status,
                                    @RequestParam(required = false) Long clientId) {
        return caseService.list(page, size, keyword, caseType, stage, status, clientId);
    }

    @GetMapping("/{id}")
    public Object detail(@PathVariable Long id) {
        Map<String, Object> detail = caseService.detail(id);
        if (detail != null) {
            detail.putAll(caseWorkspaceService.workspace(id));
        }
        return detail;
    }

    /**
     * 立案登记：内部先跑利益冲突检索。
     * 硬冲突返回 409 HARD_CONFLICT；软冲突首次返回 409 SOFT_CONFLICT，
     * 前端确认后带 acceptSoftConflict=true 二次提交。
     */
    @PostMapping("/intake")
    public ResponseEntity<?> intake(@RequestBody CaseIntakeRequest request) {
        try {
            return ResponseEntity.ok(caseService.intake(request));
        } catch (ConflictException e) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("code", e.getCode());
            body.put("message", e.getMessage());
            body.put("check", e.getCheck());
            return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
        } catch (IllegalArgumentException e) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(body);
        }
    }

    @PutMapping("/{id}/stage")
    public Map<String, Object> updateStage(@PathVariable Long id,
                                           @RequestBody Map<String, String> body) {
        try {
            return caseService.updateStage(id, body == null ? null : body.get("stage"));
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @PostMapping("/{id}/conflict-check")
    public Map<String, Object> recheckConflict(@PathVariable Long id,
                                               @RequestBody(required = false) Map<String, String> body) {
        try {
            String checkedBy = body == null ? null : body.get("checkedBy");
            Map<String, Object> result = new LinkedHashMap<>(caseService.recheckConflict(id, checkedBy));
            result.put("success", true);
            return result;
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @PostMapping("/{id}/conflict-waiver")
    public Map<String, Object> waiveConflict(@PathVariable Long id,
                                             @RequestBody(required = false) Map<String, String> body) {
        Map<String, String> req = body == null ? Map.of() : body;
        try {
            return caseService.waiveConflict(id, req.get("reason"), req.get("approver"));
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    // ==================== 案件工作台：期限 / 任务 / 提醒 ====================

    @PostMapping("/{id}/deadlines")
    public Object createDeadline(@PathVariable Long id,
                                 @RequestBody(required = false) Map<String, Object> body) {
        try {
            return caseWorkspaceService.createDeadline(id, body);
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    @PutMapping("/{id}/deadlines/{deadlineId}")
    public Object updateDeadline(@PathVariable Long id,
                                 @PathVariable Long deadlineId,
                                 @RequestBody(required = false) Map<String, Object> body) {
        try {
            return caseWorkspaceService.updateDeadline(id, deadlineId, body);
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    @DeleteMapping("/{id}/deadlines/{deadlineId}")
    public Map<String, Object> deleteDeadline(@PathVariable Long id,
                                              @PathVariable Long deadlineId) {
        try {
            caseWorkspaceService.deleteDeadline(id, deadlineId);
            return Map.of("success", true);
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    @PostMapping("/{id}/tasks")
    public Object createTask(@PathVariable Long id,
                             @RequestBody(required = false) Map<String, Object> body) {
        try {
            return caseWorkspaceService.createTask(id, body);
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    @PutMapping("/{id}/tasks/{taskId}")
    public Object updateTask(@PathVariable Long id,
                             @PathVariable Long taskId,
                             @RequestBody(required = false) Map<String, Object> body) {
        try {
            return caseWorkspaceService.updateTask(id, taskId, body);
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    @DeleteMapping("/{id}/tasks/{taskId}")
    public Map<String, Object> deleteTask(@PathVariable Long id,
                                          @PathVariable Long taskId) {
        try {
            caseWorkspaceService.deleteTask(id, taskId);
            return Map.of("success", true);
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    @GetMapping("/reminders")
    public Map<String, Object> reminders(@RequestParam(defaultValue = "7") int days) {
        return caseWorkspaceService.reminders(days);
    }

    // ==================== 案卷文件 ====================

    @PostMapping("/{id}/files")
    public Object uploadFile(@PathVariable Long id,
                             @RequestParam("file") MultipartFile file,
                             @RequestParam(required = false) String category,
                             @RequestParam(required = false) String note,
                             @RequestParam(required = false) String uploadedBy) {
        try {
            return caseFileService.upload(id, file, category, note, uploadedBy);
        } catch (IllegalArgumentException e) {
            return error(e);
        } catch (Exception e) {
            log.error("案卷文件上传失败: caseId={}", id, e);
            return error(new IllegalArgumentException("上传失败: " + e.getMessage()));
        }
    }

    @GetMapping("/{id}/files/{fileId}/download")
    public ResponseEntity<Resource> downloadFile(@PathVariable Long id,
                                                 @PathVariable Long fileId) {
        try {
            CaseFile file = caseFileService.requireFile(id, fileId);
            Path path = caseFileService.pathOf(file);
            if (!Files.exists(path)) {
                return ResponseEntity.notFound().build();
            }
            MediaType mediaType;
            try {
                mediaType = file.getContentType() == null || file.getContentType().isBlank()
                        ? MediaType.APPLICATION_OCTET_STREAM
                        : MediaType.parseMediaType(file.getContentType());
            } catch (Exception e) {
                mediaType = MediaType.APPLICATION_OCTET_STREAM;
            }
            return ResponseEntity.ok()
                    .contentType(mediaType)
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename(file.getOriginalName(), StandardCharsets.UTF_8)
                            .build().toString())
                    .body(new FileSystemResource(path));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.notFound().build();
        }
    }

    @DeleteMapping("/{id}/files/{fileId}")
    public Map<String, Object> deleteFile(@PathVariable Long id,
                                          @PathVariable Long fileId) {
        try {
            caseFileService.delete(id, fileId);
            return Map.of("success", true);
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    // ==================== 证据清单 ====================

    @PostMapping("/{id}/evidence")
    public Object createEvidence(@PathVariable Long id,
                                 @RequestBody(required = false) Map<String, Object> body) {
        try {
            return caseEvidenceService.create(id, body);
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    @PutMapping("/{id}/evidence/{evidenceId}")
    public Object updateEvidence(@PathVariable Long id,
                                 @PathVariable Long evidenceId,
                                 @RequestBody(required = false) Map<String, Object> body) {
        try {
            return caseEvidenceService.update(id, evidenceId, body);
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    @DeleteMapping("/{id}/evidence/{evidenceId}")
    public Map<String, Object> deleteEvidence(@PathVariable Long id,
                                              @PathVariable Long evidenceId) {
        try {
            caseEvidenceService.delete(id, evidenceId);
            return Map.of("success", true);
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    private static Map<String, Object> error(IllegalArgumentException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("message", e.getMessage());
        return body;
    }
}
