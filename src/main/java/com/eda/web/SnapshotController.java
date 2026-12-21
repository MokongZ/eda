package com.eda.web;

import com.eda.dto.resp.SnapshotResp;
import com.eda.service.SnapshotMaintenanceService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/snapshots")
public class SnapshotController {

    private final SnapshotMaintenanceService service;

    public SnapshotController(SnapshotMaintenanceService service) {
        this.service = service;
    }

    @GetMapping
    public List<SnapshotResp> recent(@RequestParam(defaultValue = "20") int limit) {
        return service.recent(limit).stream().map(SnapshotResp::from).toList();
    }

    @GetMapping("/{id}")
    public SnapshotResp get(@PathVariable String id) {
        return service.findById(id)
                .map(SnapshotResp::from)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "snapshot not found: " + id));
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        if (!service.delete(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "snapshot not found: " + id);
        }
        return Map.of("deleted", true, "snapshotId", id);
    }
}
