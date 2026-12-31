package com.eda.web;

import com.eda.config.ApiSecurityProperties.Role;
import com.eda.product.ConnectorProfiles.Enrollment;
import com.eda.product.ManagedPlatformRegistry;
import com.eda.web.security.ApiAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/platform/v2/registry")
@ConditionalOnProperty(prefix="eda.platform-v2",name={"enabled","managed-registry"},havingValue="true")
public class PlatformRegistryController {
    private final ManagedPlatformRegistry registry;
    public PlatformRegistryController(ManagedPlatformRegistry registry){this.registry=registry;}
    @GetMapping("/choices")
    public java.util.List<?> choices(@RequestParam String source,@RequestParam String scope,@RequestParam String target){
        ApiAccess.require(Role.SOURCE_ADMIN,source,scope,target);
        return registry.choices(ApiAccess.current().principalId(),source,scope,target);
    }
    @GetMapping("/routes")
    public java.util.List<ManagedPlatformRegistry.RouteView> routes(){
        var roles=ApiAccess.current().roles();
        if(java.util.Collections.disjoint(roles, java.util.Set.of(
                Role.SOURCE_ADMIN, Role.OBSERVER, Role.OPERATOR, Role.INGESTOR))){
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.FORBIDDEN,"route access denied");
        }
        return registry.list(ApiAccess.current().principalId(),s->ApiAccess.visible(s.sourceId(),s.scopeKey(),s.targetId()));
    }
    @PostMapping("/routes")
    public ManagedPlatformRegistry.RouteView enroll(@RequestParam String source,@RequestParam String scope,
          @RequestParam String target,@RequestParam String sourceProfile,@RequestParam String targetProfile){
        ApiAccess.require(Role.SOURCE_ADMIN,source,scope,target);
        return registry.enroll(ApiAccess.current().principalId(),new Enrollment(source,scope,target,sourceProfile,targetProfile));
    }
}
