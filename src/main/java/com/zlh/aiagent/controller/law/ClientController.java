package com.zlh.aiagent.controller.law;

import com.zlh.aiagent.data.law.ClientRequest;
import com.zlh.aiagent.service.law.ClientService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/client")
public class ClientController {

    @Autowired
    private ClientService clientService;

    @GetMapping("/list")
    public Map<String, Object> list(@RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "20") int size,
                                    @RequestParam(required = false) String keyword,
                                    @RequestParam(required = false) String clientType,
                                    @RequestParam(required = false) String status) {
        return clientService.list(page, size, keyword, clientType, status);
    }

    @GetMapping("/search")
    public List<Map<String, Object>> search(@RequestParam(required = false) String keyword) {
        return clientService.search(keyword);
    }

    @GetMapping("/{id}")
    public Object detail(@PathVariable Long id) {
        return clientService.detail(id);
    }

    @PostMapping("/add")
    public Map<String, Object> add(@RequestBody ClientRequest request) {
        try {
            return clientService.create(request);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @PutMapping("/update/{id}")
    public Map<String, Object> update(@PathVariable Long id, @RequestBody ClientRequest request) {
        try {
            return clientService.update(id, request);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    @DeleteMapping("/delete/{id}")
    public Map<String, Object> delete(@PathVariable Long id) {
        try {
            return clientService.deactivate(id);
        } catch (IllegalArgumentException e) {
            return Map.of("success", false, "message", e.getMessage());
        }
    }
}
