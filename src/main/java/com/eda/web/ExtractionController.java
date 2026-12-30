package com.eda.web;

import com.eda.web.security.ApiAccess;
import com.eda.config.ApiSecurityProperties.Role;
import com.eda.dto.req.RunRequest;
import com.eda.dto.resp.ChangeResp;
import com.eda.dto.resp.RunResponse;
import com.eda.service.ExtractionService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/extractions")
public class ExtractionController {

    private final ExtractionService service;

    public ExtractionController(ExtractionService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Long> submit(@RequestBody RunRequest req,
            @org.springframework.web.bind.annotation.RequestHeader(name="Idempotency-Key",required=false) String key) {
        var request=req.toDomain();
        if(request.triggerType()!=com.eda.domain.enums.TriggerType.MANUAL)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"manual trigger required");
        ApiAccess.require(Role.INGESTOR,request.dataSourceId(),request.scope().scopeKey());
        long runId = service.submitIdempotent(request,ApiAccess.current().principalId(),"EXTRACTION_SUBMIT",key);
        return Map.of("runId", runId);
    }

    @GetMapping("/{id}")
    public RunResponse get(@PathVariable long id) {
        ApiAccess.role(Role.OBSERVER);
        var run = service.getRun(id);
        if (run == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "run not found: " + id);
        }
        ApiAccess.require(Role.OBSERVER,run.dataSourceId(),run.scopeKey(),service.targetOf(id).orElse(null));
        return RunResponse.from(run);
    }

    @PostMapping("/{id}/replay")
    public RunResponse replay(@PathVariable long id) {
        authorizeRun(id,Role.OPERATOR);
        return RunResponse.from(service.replay(id));
    }

    @PostMapping("/{id}/abort")
    public RunResponse abort(@PathVariable long id) {
        authorizeRun(id,Role.OPERATOR);
        return RunResponse.from(service.abortFailed(id));
    }

    @PostMapping("/{id}/retry")
    public RunResponse retry(@PathVariable long id) {
        authorizeRun(id,Role.OPERATOR);
        return RunResponse.from(service.replay(id));
    }

    @GetMapping("/{id}/changes")
    public ResponseEntity<List<ChangeResp>> changes(@PathVariable long id,
            @RequestParam(defaultValue="-1") int afterPhase,
            @RequestParam(defaultValue="0") long afterId,
            @RequestParam(defaultValue="100") int limit) {
        ApiAccess.role(Role.OBSERVER);
        var run=service.getRun(id);
        if(run==null)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"run not found");
        ApiAccess.require(Role.OBSERVER,run.dataSourceId(),run.scopeKey(),service.targetOf(id).orElse(null));
        if(afterPhase < -1 || afterPhase>3 || afterId<0 || limit<1 || limit>500)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"invalid cursor or page size");
        // Nonterminal/failed fixture runs may have an incomplete staged change set.
        if(run.status()!=com.eda.domain.enums.ExtractionStatus.SUCCEEDED)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"changes are not finalized");
        var page=service.changePage(id,afterPhase,afterId,limit);
        var response=ResponseEntity.ok();
        if(!page.isEmpty()){
            var last=page.get(page.size()-1);
            response.header("X-Next-Change-Phase",Integer.toString(last.phase()));
            response.header("X-Next-Change-Id",Long.toString(last.id()));
        }
        return response.body(page.stream().map(row->ChangeResp.from(row.change())).toList());
    }

    @GetMapping
    public List<RunResponse> recent(@RequestParam(defaultValue = "20") int limit) {
        ApiAccess.role(Role.OBSERVER);
        return RunResponse.from(service.recent(limit, run ->
                ApiAccess.canReadScope(run.dataSourceId(), run.scopeKey())
                && ApiAccess.visible(run.dataSourceId(),run.scopeKey(),service.targetOf(run.id()).orElse(null))));
    }
    private void authorizeRun(long id,Role role){
        ApiAccess.role(role);
        var run=service.getRun(id);
        if(run==null)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"run not found");
        ApiAccess.require(role,run.dataSourceId(),run.scopeKey(),service.targetOf(id).orElse(null));
    }
}
