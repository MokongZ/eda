package com.eda.web;

import com.eda.web.security.ApiAccess;
import com.eda.config.ApiSecurityProperties.Role;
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
    private final com.eda.service.ExtractionService extraction;

    public SnapshotController(SnapshotMaintenanceService service,com.eda.service.ExtractionService extraction) {
        this.service = service;
        this.extraction=extraction;
    }

    @GetMapping
    public List<SnapshotResp> recent(@RequestParam(defaultValue = "20") int limit) {
        ApiAccess.role(Role.OBSERVER);
        return service.recent(limit, meta ->
                ApiAccess.canReadScope(meta.dataSourceId(), meta.scopeKey())
                && ApiAccess.visible(meta.dataSourceId(),meta.scopeKey(),target(meta))).stream().map(SnapshotResp::from).toList();
    }

    @GetMapping("/{id}")
    public SnapshotResp get(@PathVariable String id) {
        ApiAccess.role(Role.OBSERVER);
        var meta=service.findById(id).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"snapshot not found"));
        ApiAccess.require(Role.OBSERVER,meta.dataSourceId(),meta.scopeKey(),target(meta));
        return SnapshotResp.from(meta);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        ApiAccess.role(Role.MAINTAINER);
        var meta=service.findById(id).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"snapshot not found"));
        ApiAccess.require(Role.MAINTAINER,meta.dataSourceId(),meta.scopeKey(),target(meta));
        if (!service.delete(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "snapshot not found: " + id);
        }
        return Map.of("deleted", true, "snapshotId", id);
    }
    private String target(com.eda.domain.model.SnapshotMeta meta){
        var owner=extraction.getRun(meta.runId());
        if(owner==null || !owner.dataSourceId().equals(meta.dataSourceId()) || !owner.scopeKey().equals(meta.scopeKey())) return null;
        return extraction.targetOf(owner.id()).orElse(null);
    }
}
