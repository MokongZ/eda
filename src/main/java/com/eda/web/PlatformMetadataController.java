package com.eda.web;

import com.eda.config.ApiSecurityProperties.Role;
import com.eda.domain.enums.AccessMode;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.product.ManagedPlatformRegistry;
import com.eda.product.MetadataObservationService;
import com.eda.web.security.ApiAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** P8-A metadata-only; raw preview values disabled without source and target field ACL. */
@RestController
@RequestMapping("/api/platform/v2/metadata")
@ConditionalOnProperty(prefix="eda.platform-v2",name={"enabled","managed-registry"},havingValue="true")
public class PlatformMetadataController {
    private static final int RESPONSE_CAP=1024*1024;
    private final ManagedPlatformRegistry registry;
    private final ObjectMapper mapper;
    private final MetadataObservationService service=new MetadataObservationService();
    public PlatformMetadataController(ManagedPlatformRegistry registry,ObjectMapper mapper){this.registry=registry;this.mapper=mapper;}
    @PostMapping
    public ResponseEntity<byte[]> metadata(@RequestParam String source,@RequestParam String scope,@RequestParam AccessMode mode,
            @RequestParam String target)throws IOException{
        ApiAccess.require(Role.SOURCE_ADMIN,source,scope,target);ApiAccess.role(Role.OBSERVER);
        Selection s=new Selection(source,scope,mode,target);
        var id=ApiAccess.current().principalId();
        var principal=new Principal(id,Set.of(new Grant(s,Permission.OBSERVE)));
        var catalog=registry.catalogForRoute(id,s,null);
        // Singleton controller and single process-local permit; excess source reads fail closed.
        var result=discover(catalog,principal,s);
        CappedJson out=new CappedJson();
        try{mapper.writeValue(out,result);}
        catch(IOException failure){
            for(Throwable cause=failure;cause!=null;cause=cause.getCause())
                if(cause instanceof CapExceeded)throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"metadata response exceeds cap");
            throw failure;
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(out.bytes());
    }
    private com.eda.product.BusinessMetadataV1.Discovery discover(Catalog catalog,Principal principal,Selection s){
        try{return service.discover(catalog,principal,s);}
        catch(MetadataObservationService.Busy busy){throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"metadata observation busy");}
    }
    private static final class CapExceeded extends IOException { CapExceeded(){super("metadata cap");} }
    private static final class CappedJson extends OutputStream {
        private final ByteArrayOutputStream output=new ByteArrayOutputStream();
        @Override public void write(int b)throws IOException{
            if(output.size()>=RESPONSE_CAP)throw new CapExceeded();output.write(b);
        }
        @Override public void write(byte[] b,int off,int len)throws IOException{
            if(len<0||len>RESPONSE_CAP-output.size())throw new CapExceeded();output.write(b,off,len);
        }
        byte[] bytes(){return output.toByteArray();}
    }
}
