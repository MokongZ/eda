package com.eda.web.security;

import com.eda.config.ApiSecurityProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

/** Authorization tied to the authenticated server-side principal; no identity taken from request body. */
public final class ApiAccess {
    static final String ATTRIBUTE=ApiAccess.class.getName()+".principal";
    public static final String FIXTURE_TARGET="offline-fixture-v1";
    private ApiAccess(){}

    public static ApiSecurityProperties.Token current() {
        if(!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"authentication required");
        HttpServletRequest request=attributes.getRequest();
        Object principal=request.getAttribute(ATTRIBUTE);
        if(!(principal instanceof ApiSecurityProperties.Token token))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"authentication required");
        return token;
    }

    public static void role(ApiSecurityProperties.Role role) {
        if(!current().roles().contains(role))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"operation not permitted");
    }

    public static boolean canReadScope(String source, String scope) {
        return current().grants().stream().anyMatch(grant ->
                (grant.source().equals("*") || grant.source().equals(source))
                && (grant.scope().equals("*") || grant.scope().equals(scope)));
    }

    public static boolean visible(String source,String scope,String target) {
        return target!=null&&current().allows(source,scope,target);
    }
    public static boolean visible(String source,String scope){return visible(source,scope,FIXTURE_TARGET);}

    public static void require(ApiSecurityProperties.Role role,String source,String scope) {
        role(role);
        if(!visible(source,scope,FIXTURE_TARGET))throw new ResponseStatusException(HttpStatus.NOT_FOUND,"resource not found");
    }
    public static void require(ApiSecurityProperties.Role role,String source,String scope,String target) {
        role(role);
        if(!visible(source,scope,target))throw new ResponseStatusException(HttpStatus.NOT_FOUND,"resource not found");
    }
    public static void requireAnySourceTarget(ApiSecurityProperties.Role role,String source,String target) {
        role(role);
        if(current().grants().stream().noneMatch(grant->(grant.source().equals("*")||grant.source().equals(source))
                &&(grant.target().equals("*")||grant.target().equals(target))))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"resource not found");
    }
}
