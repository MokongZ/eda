package com.eda.mvp;

import com.eda.mvp.MvpDataService.*;
import com.eda.web.security.ApiAccess;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

/**
 * Open authenticated business data & cross-system association query service
 * for both the console Data Browser and downstream consumers.
 */
@RestController
@RequestMapping("/api/data")
@ConditionalOnProperty(prefix = "eda.mvp", name = "enabled", havingValue = "true")
public class MvpDataController {
    private final MvpDataService dataService;

    public MvpDataController(MvpDataService dataService) {
        this.dataService = dataService;
    }

    @GetMapping("/models")
    public List<ModelCatalogEntry> listModels() {
        return dataService.listAuthorizedModels(ApiAccess.current());
    }

    @GetMapping("/models/{modelId}/records")
    public List<CanonicalRecordSummary> queryRecords(
            @PathVariable String modelId,
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "after", required = false) String after,
            @RequestParam(name = "afterSourceId", required = false) String afterSourceId,
            @RequestParam(name = "afterScopeKey", required = false) String afterScopeKey,
            @RequestParam(name = "limit", defaultValue = "50") int limit
    ) {
        return dataService.queryRecords(ApiAccess.current(), modelId, q, after, afterSourceId, afterScopeKey, limit);
    }

    @GetMapping("/models/{modelId}/record")
    public CanonicalRecordDetail getRecordDetailByParam(
            @PathVariable String modelId,
            @RequestParam(name = "recordId") String recordId,
            @RequestParam(name = "sourceId", required = false) String sourceId,
            @RequestParam(name = "scopeKey", required = false) String scopeKey
    ) {
        return dataService.getRecordDetail(ApiAccess.current(), modelId, recordId, sourceId, scopeKey);
    }

    @GetMapping("/models/{modelId}/records/{recordId}")
    public CanonicalRecordDetail getRecordDetail(
            @PathVariable String modelId,
            @PathVariable String recordId,
            @RequestParam(name = "sourceId", required = false) String sourceId,
            @RequestParam(name = "scopeKey", required = false) String scopeKey
    ) {
        return dataService.getRecordDetail(ApiAccess.current(), modelId, recordId, sourceId, scopeKey);
    }

    @GetMapping("/associations/{ruleId}/edges")
    public List<AssociationEdgeView> listAssociationEdges(
            @PathVariable String ruleId,
            @RequestParam(name = "limit", defaultValue = "100") int limit
    ) {
        return dataService.listRuleEdges(ApiAccess.current(), ruleId, limit);
    }
}
