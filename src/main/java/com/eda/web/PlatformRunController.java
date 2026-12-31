package com.eda.web;

import com.eda.config.ApiSecurityProperties.Role;
import com.eda.domain.enums.AccessMode;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.platform.PlatformResumeCoordinatorV2.Mode;
import com.eda.platform.PlatformRunProvider;
import com.eda.platform.PlatformRunServiceV2.RunView;
import com.eda.web.security.ApiAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

/** Selection and idempotency only. Endpoint URLs, credentials, payloads and grants are server-owned. */
@RestController
@RequestMapping("/api/platform/v2")
@ConditionalOnProperty(prefix="eda.platform-v2",name="enabled",havingValue="true")
public class PlatformRunController {
    private final PlatformRunProvider provider;
    private final java.util.concurrent.Semaphore lineagePermits=new java.util.concurrent.Semaphore(1);
    public PlatformRunController(PlatformRunProvider provider){this.provider=provider;}
    private static Selection selection(String source,String scope,AccessMode mode,String target){
        return new Selection(source,scope,mode,target);
    }
    private static Principal principal(Selection s){
        return ApiAccess.principal(ApiAccess.current(),s);
    }
    @PostMapping("/requests")
    public RunView accept(@RequestParam String source,@RequestParam String scope,@RequestParam AccessMode mode,
                          @RequestParam String target,@RequestHeader("Idempotency-Key") String key){
        Selection s=selection(source,scope,mode,target);
        ApiAccess.require(Role.INGESTOR,source,scope,target);ApiAccess.role(Role.OPERATOR);
        return provider.current(ApiAccess.current().principalId(),s,null).accept(s,key,()->principal(s));
    }
    @GetMapping("/requests/{runId}")
    public RunView status(@PathVariable String runId,@RequestParam long sequence,@RequestParam String source,
                          @RequestParam String scope,@RequestParam AccessMode mode,@RequestParam String target){
        Selection s=selection(source,scope,mode,target);ApiAccess.require(Role.OBSERVER,source,scope,target);
        return provider.current(ApiAccess.current().principalId(),s,null).status(s,runId,sequence,()->principal(s));
    }
    @GetMapping("/requests/{runId}/lineage")
    public com.eda.platform.PlatformRunServiceV2.LineageView lineage(@PathVariable String runId,@RequestParam long sequence,
            @RequestParam String source,@RequestParam String scope,@RequestParam AccessMode mode,@RequestParam String target){
        Selection s=selection(source,scope,mode,target);ApiAccess.require(Role.OBSERVER,source,scope,target);
        if(!lineagePermits.tryAcquire())throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"lineage lookup busy");
        try{return provider.current(ApiAccess.current().principalId(),s,null).lineage(s,runId,sequence,()->principal(s));}
        finally{lineagePermits.release();}
    }
    @GetMapping("/requests/by-key")
    public RunView byKey(@RequestParam String source,@RequestParam String scope,@RequestParam AccessMode mode,
                         @RequestParam String target,@RequestHeader("Idempotency-Key") String key){
        Selection s=selection(source,scope,mode,target);
        ApiAccess.require(Role.INGESTOR,source,scope,target);ApiAccess.role(Role.OPERATOR);
        return provider.current(ApiAccess.current().principalId(),s,null).statusByKey(s,key,()->principal(s));
    }
    @GetMapping("/capacity")
    public com.eda.platform.JdbcPlatformLedger.Usage capacity(@RequestParam String source,@RequestParam String scope,
                                                           @RequestParam AccessMode mode,@RequestParam String target){
        Selection s=selection(source,scope,mode,target);
        ApiAccess.require(Role.OBSERVER,source,scope,target);
        return provider.current(ApiAccess.current().principalId(),s,null).capacity(s,()->principal(s));
    }
    @GetMapping("/requests/pending")
    public java.util.List<RunView> pendingRequest(@RequestParam String source,@RequestParam String scope,
                                                 @RequestParam AccessMode mode,@RequestParam String target){
        Selection s=selection(source,scope,mode,target);
        Role role=ApiAccess.current().roles().contains(Role.OBSERVER)?Role.OBSERVER:Role.OPERATOR;
        ApiAccess.require(role,source,scope,target);
        return provider.current(ApiAccess.current().principalId(),s,null).pendingRequest(s,()->principal(s)).stream().toList();
    }
    @GetMapping("/requests/pending-reservation")
    public java.util.List<RunView> pending(@RequestParam String source,@RequestParam String scope,
                                          @RequestParam AccessMode mode,@RequestParam String target){
        Selection s=selection(source,scope,mode,target);ApiAccess.require(Role.OPERATOR,source,scope,target);
        return provider.current(ApiAccess.current().principalId(),s,null).pending(s,()->principal(s)).stream().toList();
    }
    @PostMapping("/requests/{runId}/cancel-reservation")
    public RunView cancel(@PathVariable String runId,@RequestParam long sequence,@RequestParam String source,
                          @RequestParam String scope,@RequestParam AccessMode mode,@RequestParam String target){
        Selection s=selection(source,scope,mode,target);ApiAccess.require(Role.OPERATOR,source,scope,target);
        return provider.current(ApiAccess.current().principalId(),s,null).cancel(s,runId,sequence,()->principal(s));
    }
    @PostMapping("/requests/{runId}/resume")
    public RunView resume(@PathVariable String runId,@RequestParam long sequence,@RequestParam String source,
                          @RequestParam String scope,@RequestParam AccessMode mode,@RequestParam String target,
                          @RequestParam Mode operation){
        Selection s=selection(source,scope,mode,target);ApiAccess.require(Role.OPERATOR,source,scope,target);
        if(operation==Mode.EXECUTE)ApiAccess.role(Role.INGESTOR);
        return provider.current(ApiAccess.current().principalId(),s,sequence).resume(s,runId,sequence,operation,()->principal(s));
    }
}
