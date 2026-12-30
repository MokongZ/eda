package com.eda.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import java.util.List;
import java.util.Set;

@ConfigurationProperties(prefix="eda.security")
public record ApiSecurityProperties(boolean allowTestFixture,List<ApiSecurityProperties.Token> tokens) {
    public ApiSecurityProperties {tokens=tokens==null?List.of():List.copyOf(tokens);}
    public enum Role { OBSERVER,INGESTOR,OPERATOR,SOURCE_ADMIN,MAINTAINER }
    public record Grant(String source,String scope,String target) {
        public Grant {
            if(source==null||source.isBlank()||scope==null||scope.isBlank()||target==null||target.isBlank())
                throw new IllegalArgumentException("invalid API scope grant");
        }
        boolean matches(String s,String k,String t){
            return (source.equals("*")||source.equals(s))&&(scope.equals("*")||scope.equals(k))
                    &&(target.equals("*")||target.equals(t));
        }
    }
    public record Token(String principalId,String sha256,Set<Role> roles,List<Grant> grants) {
        public Token {
            if(principalId==null||principalId.isBlank()||principalId.length()>128
                    ||sha256==null||!sha256.matches("[a-f0-9]{64}"))throw new IllegalArgumentException("invalid API credential configuration");
            roles=roles==null?Set.of():Set.copyOf(roles);
            grants=grants==null?List.of():List.copyOf(grants);
        }
        public boolean allows(String source,String scope,String target) {
            return grants.stream().anyMatch(grant->grant.matches(source,scope,target));
        }
    }
}
