package com.eda.control;

import com.eda.control.ExecutionPort.RecoveryAction;
import com.eda.control.PipelineCenter.*;
import com.eda.web.security.ApiAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Set;

@RestController
@RequestMapping("/api/control")
@ConditionalOnExpression("${eda.control.enabled:false} or ${eda.mvp.enabled:false} or ${eda.fixture-mode:false} or (${eda.platform-v2.enabled:false} and ${eda.platform-v2.managed-registry:false})")
public class ControlController {
    private final PipelineCenter center;
    public ControlController(PipelineCenter center) { this.center = center; }

    public record Workspace(Set<com.eda.config.ApiSecurityProperties.Role> roles,
                            List<ExecutionPort.Choice> routes, List<Pipeline> pipelines) {}

    @GetMapping
    public Workspace workspace() {
        var actor = ApiAccess.current();
        return new Workspace(actor.roles(), center.choices(actor), center.list(actor));
    }
    @PostMapping("/pipelines")
    public Pipeline create(@RequestBody Draft draft) { return center.save(ApiAccess.current(), null, draft); }
    @PutMapping("/pipelines/{id}")
    public Pipeline edit(@PathVariable String id, @RequestBody Draft draft) { return center.save(ApiAccess.current(), id, draft); }
    @PostMapping("/pipelines/{id}/publish")
    public Pipeline publish(@PathVariable String id, @RequestParam int expected) {
        return center.transition(ApiAccess.current(), id, expected, true);
    }
    @PostMapping("/pipelines/{id}/disable")
    public Pipeline disable(@PathVariable String id, @RequestParam int expected) {
        return center.transition(ApiAccess.current(), id, expected, false);
    }
    @GetMapping("/pipelines/{id}/history")
    public List<Revision> history(@PathVariable String id) { return center.history(ApiAccess.current(), id); }
    @PostMapping("/pipelines/{id}/runs")
    public Run start(@PathVariable String id, @RequestBody Launch launch) { return center.start(ApiAccess.current(), id, launch); }
    @GetMapping("/pipelines/{id}/runs")
    public List<Run> runs(@PathVariable String id) { return center.runs(ApiAccess.current(), id); }
    @PostMapping("/pipelines/{id}/runs/{requestId}/recover")
    public Run recover(@PathVariable String id, @PathVariable String requestId, @RequestParam RecoveryAction action) {
        return center.recover(ApiAccess.current(), id, requestId, action);
    }
}
