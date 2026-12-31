package com.eda.web;

import com.eda.config.ApiSecurityProperties.Role;
import com.eda.domain.enums.AccessMode;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.product.*;
import com.eda.web.security.ApiAccess;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.io.IOException;
import java.util.Set;

/** P9-B bounded declarative preview/publish for managed reference routes. */
@RestController
@RequestMapping("/api/platform/v2/mapping")
@ConditionalOnProperty(prefix="eda.platform-v2",name={"enabled","managed-registry","mapping-management"},havingValue="true")
public class PlatformMappingController {
    private static final int REQUEST_CAP=256*1024;
    private final ManagedPlatformRegistry registry;
    private final ObjectReader draftReader;
    private final MappingPublicationService service;
    public PlatformMappingController(ManagedPlatformRegistry registry,ObjectMapper mapper,
            @org.springframework.beans.factory.annotation.Value("${eda.platform-v2.preview-key:}") String key,
            @org.springframework.beans.factory.annotation.Value("${eda.platform-v2.multi-instance:false}") boolean multiInstance){
        if(key.isEmpty() && multiInstance)throw new IllegalArgumentException("shared preview key required for multi-instance mode");
        service=key.isEmpty()?new MappingPublicationService():new MappingPublicationService(java.time.Clock.systemUTC(),key);
        this.registry=registry;
        draftReader=mapper.readerFor(MappingDraftV1.class).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }
    private static Selection authorize(String source,String scope,AccessMode mode,String target){
        ApiAccess.require(Role.SOURCE_ADMIN,source,scope,target);ApiAccess.role(Role.OBSERVER);
        return new Selection(source,scope,mode,target);
    }
    private static Principal principal(Selection s){return new Principal(ApiAccess.current().principalId(),Set.of(new Grant(s,Permission.OBSERVE)));}
    private MappingDraftV1.Compiled draft(HttpServletRequest request)throws IOException{
        if(request.getContentLengthLong()>REQUEST_CAP)throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"mapping draft exceeds cap");
        byte[] bytes=request.getInputStream().readNBytes(REQUEST_CAP+1);
        if(bytes.length>REQUEST_CAP)throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"mapping draft exceeds cap");
        try{return MappingDraftV1.encode(draftReader.readValue(bytes));}
        catch(com.fasterxml.jackson.core.JsonProcessingException invalid){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"invalid mapping draft");}
    }
    @PostMapping(value="/preview",consumes="application/json")
    public MappingPublicationService.Preview preview(@RequestParam String source,@RequestParam String scope,@RequestParam AccessMode mode,
            @RequestParam String target,@RequestParam String current,HttpServletRequest request)throws IOException{
        Selection s=authorize(source,scope,mode,target);
        Principal actor=principal(s);Catalog catalog=registry.catalogForRoute(actor.id(),s,null);catalog.authorize(actor,s,Permission.OBSERVE);
        try{return service.preview(catalog,actor,s,current,draft(request));}
        catch(MappingPublicationService.Busy busy){throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"mapping preview busy");}
    }
    @PostMapping(value="/publish",consumes="application/json")
    public ManagedPlatformRegistry.RouteView publish(@RequestParam String source,@RequestParam String scope,@RequestParam AccessMode mode,
            @RequestParam String target,@RequestParam String current,@RequestHeader("X-Preview-Token") String token,HttpServletRequest request)throws IOException{
        Selection s=authorize(source,scope,mode,target);
        Principal actor=principal(s);Catalog catalog=registry.catalogForRoute(actor.id(),s,null);catalog.authorize(actor,s,Permission.OBSERVE);var definition=draft(request);
        MappingPublicationService.Confirmed confirmed;
        try{confirmed=service.confirm(catalog,actor,s,current,definition,token);}
        catch(MappingPublicationService.Busy busy){throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"mapping preview busy");}
        // Recheck server-owned logical auth after read. Registry also rechecks exact physical profile and version CAS.
        authorize(source,scope,mode,target);
        if(!actor.id().equals(ApiAccess.current().principalId()))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"authorization changed");
        return registry.publishMapping(actor.id(),s,current,definition,confirmed);
    }
}
