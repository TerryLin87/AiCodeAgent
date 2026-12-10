package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.data.entity.law.KnowledgeDoc;
import com.zlh.aiagent.service.law.KnowledgeService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestController
@RequestMapping("/api/knowledge")
public class KnowledgeController {

    @Autowired
    private KnowledgeService knowledgeService;

    @PostMapping("/upload")
    public Map<String, Object> upload(@RequestParam("file") MultipartFile file,
                                      @RequestParam(required = false) String title,
                                      @RequestParam(required = false) String category) {
        try {
            return knowledgeService.upload(file, title, category);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @GetMapping("/list")
    public Map<String, Object> list(@RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "20") int size,
                                    @RequestParam(required = false) String keyword,
                                    @RequestParam(required = false) String category) {
        return knowledgeService.list(page, size, keyword, category);
    }

    @GetMapping("/{id}")
    public Object detail(@PathVariable Long id) {
        return knowledgeService.detail(id);
    }

    @PostMapping("/search")
    public Map<String, Object> search(@RequestBody Map<String, Object> body) {
        String query = body.get("query") == null ? null : body.get("query").toString();
        int topK = body.get("topK") != null ? ((Number) body.get("topK")).intValue() : 8;
        double minScore = body.get("minScore") != null
                ? ((Number) body.get("minScore")).doubleValue() : 0.35;
        try {
            return knowledgeService.search(query, topK, minScore);
        } catch (Exception e) {
            return Map.of("total", 0, "list", java.util.List.of(), "message", "知识库检索失败: " + e.getMessage());
        }
    }

    @PostMapping("/{id}/reindex")
    public Map<String, Object> reindex(@PathVariable Long id) {
        try {
            return knowledgeService.reindex(id);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id) {
        try {
            return knowledgeService.delete(id);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @GetMapping("/download/{id}")
    public ResponseEntity<byte[]> download(@PathVariable Long id) {
        KnowledgeDoc doc = knowledgeService.detail(id);
        if (doc == null) {
            return ResponseEntity.notFound().build();
        }
        byte[] bytes = knowledgeService.downloadOriginal(doc);
        if (bytes == null || bytes.length == 0) {
            return ResponseEntity.notFound().build();
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(doc.getOriginalFileName(), StandardCharsets.UTF_8).build());
        return new ResponseEntity<>(bytes, headers, HttpStatus.OK);
    }
}
