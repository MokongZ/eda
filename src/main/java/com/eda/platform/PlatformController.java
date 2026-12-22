package com.eda.platform;

import com.eda.platform.PlatformModels.Batch;
import com.eda.platform.PlatformModels.CandidateGroup;
import com.eda.platform.PlatformModels.CreateInstanceReq;
import com.eda.platform.PlatformModels.Decision;
import com.eda.platform.PlatformModels.DecisionReq;
import com.eda.platform.PlatformModels.Entity;
import com.eda.platform.PlatformModels.Instance;
import com.eda.platform.PlatformModels.PullResult;
import com.eda.platform.PlatformModels.PushResult;
import com.eda.platform.PlatformModels.QualityIssue;
import com.eda.platform.PlatformModels.Receipt;
import com.eda.platform.PlatformModels.RelationView;
import com.eda.platform.PlatformModels.TraceView;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** REST API for the M1-Lite vertical slice (ingest, mapping/quarantine, linking, decisions, trace). */
@RestController
@RequestMapping("/api/v1")
public class PlatformController {

    private final PlatformService service;

    public PlatformController(PlatformService service) {
        this.service = service;
    }

    @GetMapping("/instances")
    public List<Instance> instances(@RequestParam(required = false) String project) {
        return service.listInstances(project);
    }

    @PostMapping("/instances")
    @ResponseStatus(HttpStatus.CREATED)
    public Instance createInstance(@RequestBody CreateInstanceReq req) {
        return service.createInstance(req);
    }

    @PostMapping("/instances/{instanceKey}/pull")
    public PullResult pull(
            @PathVariable String instanceKey,
            @RequestParam(defaultValue = "A") String project,
            @RequestParam(defaultValue = "/v1") String path) {
        return service.pullWindow(project, instanceKey, path);
    }

    @PostMapping("/instances/{instanceKey}/batches")
    public PushResult pushEvents(
            @PathVariable String instanceKey,
            @RequestParam(defaultValue = "A") String project,
            @RequestBody List<JsonNode> events) {
        return service.pushEvents(project, instanceKey, events);
    }

    @GetMapping("/batches")
    public List<Batch> batches(@RequestParam(defaultValue = "A") String project) {
        return service.listBatches(project);
    }

    @GetMapping("/receipts")
    public List<Receipt> receipts(@RequestParam(defaultValue = "A") String project) {
        return service.listReceipts(project);
    }

    @GetMapping("/entities")
    public List<Entity> entities(
            @RequestParam(defaultValue = "A") String project,
            @RequestParam(required = false) String type) {
        return service.listEntities(project, type);
    }

    @GetMapping("/issues")
    public List<QualityIssue> issues(@RequestParam(defaultValue = "A") String project) {
        return service.listIssues(project);
    }

    @GetMapping("/relations")
    public List<RelationView> relations(
            @RequestParam(defaultValue = "A") String project,
            @RequestParam(defaultValue = "true") boolean includeExpired) {
        return service.listRelations(project, includeExpired);
    }

    @GetMapping("/link-states")
    public List<CandidateGroup> linkStates(@RequestParam(defaultValue = "A") String project) {
        return service.listLinkStates(project);
    }

    @PostMapping("/relations/recompute")
    public List<CandidateGroup> recompute(@RequestParam(defaultValue = "A") String project) {
        return service.recomputeRelations(project);
    }

    @PostMapping("/relations/decisions")
    @ResponseStatus(HttpStatus.CREATED)
    public Decision decide(@RequestBody DecisionReq req) {
        return service.decide(req);
    }

    @DeleteMapping("/relations/decisions/{id}")
    public Map<String, Object> revoke(@PathVariable long id) {
        service.revokeDecision(id);
        return Map.of("revoked", true, "id", id);
    }

    @GetMapping("/entities/{id}/trace")
    public TraceView trace(@PathVariable long id) {
        return service.trace(id);
    }
}
