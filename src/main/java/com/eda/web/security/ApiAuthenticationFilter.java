package com.eda.web.security;

import com.eda.config.ApiSecurityProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Default-deny ingress. Config stores SHA-256 bearer-token digests, not raw credentials. */
@Component
public final class ApiAuthenticationFilter extends OncePerRequestFilter {
    private final ApiSecurityProperties security;
    private final boolean fixtureMode;
    private final boolean testBypass;

    public ApiAuthenticationFilter(ApiSecurityProperties security,Environment env,
                                   @Value("${eda.fixture-mode:false}") boolean fixtureMode) {
        this.security=security;this.fixtureMode=fixtureMode;
        this.testBypass=fixtureMode&&security.allowTestFixture()&&env.acceptsProfiles(Profiles.of("test"));
        var digests=new HashSet<String>();
        for(var token:security.tokens())if(!digests.add(token.sha256()))throw new IllegalArgumentException("duplicate token digest");
    }
    // Authenticate every dispatcher-visible path; aliases and encoded routes do not bypass ingress policy.
    @Override protected boolean shouldNotFilter(HttpServletRequest req){return false;}
    @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)
            throws ServletException,IOException {
        if(testBypass){
            // Synthetic identity is only for isolated tests; production fixture mode remains authenticated.
            req.setAttribute(ApiAccess.ATTRIBUTE,new ApiSecurityProperties.Token("test-fixture","0".repeat(64),
                    Set.of(ApiSecurityProperties.Role.values()),List.of(new ApiSecurityProperties.Grant("*","*","*"))));
            chain.doFilter(req,res);return;
        }
        boolean loopback="127.0.0.1".equals(req.getRemoteAddr())||"::1".equals(req.getRemoteAddr())
                ||"0:0:0:0:0:0:0:1".equals(req.getRemoteAddr());
        if(!req.isSecure() && !(fixtureMode&&loopback)){
            reject(res,403,"secure transport required");
            return;
        }
        String authorization=req.getHeader("Authorization");
        if(authorization==null||!authorization.startsWith("Bearer ")||authorization.length()>1024){
            reject(res,401,"authentication required");
            return;
        }
        byte[] actual;
        try{actual=MessageDigest.getInstance("SHA-256").digest(authorization.substring(7).getBytes(StandardCharsets.UTF_8));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
        ApiSecurityProperties.Token matched=null;
        for(var token:security.tokens()){
            if(MessageDigest.isEqual(actual,HexFormat.of().parseHex(token.sha256())))matched=token;
        }
        if(matched==null){reject(res,401,"authentication required");return;}
        if("POST".equals(req.getMethod()) && req.getRequestURI().equals(req.getContextPath()+"/api/drop")
                && !matched.roles().contains(ApiSecurityProperties.Role.INGESTOR)) {
            reject(res,403,"operation not permitted");return;
        }
        req.setAttribute(ApiAccess.ATTRIBUTE,matched);
        chain.doFilter(req,res);
    }

    private static void reject(HttpServletResponse response,int status,String error)throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        if(status==401)response.setHeader("WWW-Authenticate","Bearer");
        response.getWriter().write("{\"status\":"+status+",\"message\":\""+error+"\"}");
    }
}
