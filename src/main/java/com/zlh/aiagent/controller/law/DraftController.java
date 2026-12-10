package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.service.law.DraftService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestController
@RequestMapping("/api/draft")
public class DraftController {

    @Autowired
    private DraftService draftService;

    @GetMapping("/templates")
    public Map<String, Object> templates() {
        return Map.of("list", draftService.templates());
    }

    @PostMapping("/generate")
    public Map<String, Object> generate(@RequestBody Map<String, Object> body) {
        try {
            return draftService.generate(body);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @GetMapping("/list")
    public Map<String, Object> list(@RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "20") int size,
                                    @RequestParam(required = false) String keyword) {
        return draftService.list(page, size, keyword);
    }

    @GetMapping("/{id}")
    public Object detail(@PathVariable Long id) {
        try {
            return draftService.detail(id);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        try {
            return Map.of("success", true, "draft", draftService.update(id, body));
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id) {
        try {
            return draftService.delete(id);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @PostMapping("/{id}/export")
    public Map<String, Object> export(@PathVariable Long id) {
        try {
            return draftService.export(id);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @GetMapping("/{id}/download")
    public ResponseEntity<byte[]> download(@PathVariable Long id) {
        Map<String, Object> result;
        try {
            result = draftService.download(id);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
        byte[] bytes = (byte[]) result.get("bytes");
        String fileName = String.valueOf(result.get("fileName"));
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(fileName, StandardCharsets.UTF_8).build());
        return new ResponseEntity<>(bytes, headers, HttpStatus.OK);
    }
}
