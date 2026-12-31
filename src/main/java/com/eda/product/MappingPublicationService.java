package com.eda.product;

import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.platform.PlatformPlanningV2.*;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Short-lived compare-and-confirm token. Not authentication; exact current ACL required. */
public final class MappingPublicationService {
    public record Evidence(String lane,String currentMappingVersion,String mappingVersion,
                           String sourceRegistrationVersion,long sourceOrdinal,String sourceRevision,
                           String sourceProjectionDigest,String mappedProjectionDigest,int records){}
    public record Preview(Evidence evidence,String previewToken,long expiresEpochSeconds){}
    /** Opaque successful confirmation, constructed only after fresh recomputation and token check. */
    public static final class Confirmed {
        private final Evidence evidence;private final String principal;private final long expires;
        private Confirmed(Evidence evidence,String principal,long expires){this.evidence=evidence;this.principal=principal;this.expires=expires;}
        public Evidence evidence(){return evidence;}
        public String principal(){return principal;}
        public long expiresEpochSeconds(){return expires;}
    }
    private final Clock clock;
    private final byte[] key=new byte[32];
    private final Semaphore permits=new Semaphore(1);
    public static final class Busy extends RuntimeException {public Busy(){super("mapping preview busy");}}
    public MappingPublicationService(){this(Clock.systemUTC());}
    public MappingPublicationService(Clock clock){
        this.clock=Objects.requireNonNull(clock);new SecureRandom().nextBytes(key);
    }
    /** All replicas must resolve the same secret from deployment configuration. */
    public MappingPublicationService(Clock clock,String sharedKey){
        this.clock=Objects.requireNonNull(clock);
        if(sharedKey==null || !sharedKey.matches("[0-9a-fA-F]{64}"))
            throw new IllegalArgumentException("preview key must be 32 bytes encoded as hex");
        byte[] decoded=HexFormat.of().parseHex(sharedKey);
        System.arraycopy(decoded,0,key,0,key.length);
    }
    private static void check(boolean b,String message){if(!b)throw new IllegalArgumentException(message);}
    private Evidence evaluate(Catalog catalog,Principal actor,Selection selection,String expected,MappingDraftV1.Compiled draft){
        ReceiverProtocol.requireDigest(expected);
        Binding binding=catalog.authorize(actor,selection,Permission.OBSERVE);
        check(expected.equals(binding.mappingVersion()),"active mapping version changed; refresh");
        if(!permits.tryAcquire())throw new Busy();
        try{
            FullReferenceObservation observation=catalog.observeReference(actor,selection);
            Projection mapped=draft.mapping().transform(observation.sourceProjection());
            return new Evidence(binding.route().laneId(),expected,draft.digest(),observation.registrationVersion(),
                    observation.ordinal(),observation.revision(),observation.sourceProjection().digest(),mapped.digest(),mapped.entries().size());
        }finally{permits.release();}
    }
    private byte[] mac(String principal,Evidence e,long expires){
        var d=new ReceiverProtocol.Digester("eda-p9-preview-token-v1");
        for(String field:new String[]{principal,e.lane,e.currentMappingVersion,e.mappingVersion,e.sourceRegistrationVersion,
                Long.toString(e.sourceOrdinal),e.sourceRevision,e.sourceProjectionDigest,e.mappedProjectionDigest,Integer.toString(e.records),
                Long.toString(expires)})d.add(field);
        try{
            Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,"HmacSHA256"));
            return mac.doFinal(d.finish().getBytes(StandardCharsets.US_ASCII));
        }catch(GeneralSecurityException e1){throw new IllegalStateException("preview token unavailable",e1);}
    }
    public Preview preview(Catalog catalog,Principal actor,Selection selection,String expected,MappingDraftV1.Compiled draft){
        Evidence evidence=evaluate(catalog,actor,selection,expected,draft);
        long expiration=Math.addExact(clock.instant().getEpochSecond(),300);
        return new Preview(evidence,expiration+"."+HexFormat.of().formatHex(mac(actor.id(),evidence,expiration)),expiration);
    }
    /** Exact evidence is re-observed and compared; no target operation or database publication here. */
    public Confirmed confirm(Catalog catalog,Principal actor,Selection selection,String expected,MappingDraftV1.Compiled draft,String token){
        check(token!=null&&token.matches("[0-9]{1,12}\\.[0-9a-f]{64}"),"invalid preview token");
        int separator=token.indexOf('.');long expiration=Long.parseLong(token.substring(0,separator));
        long now=clock.instant().getEpochSecond();
        check(expiration>=now&&expiration-now<=300,"preview token expired; preview again");
        Evidence actual=evaluate(catalog,actor,selection,expected,draft);
        now=clock.instant().getEpochSecond();
        check(expiration>=now&&expiration-now<=300,"preview token expired; preview again");
        check(MessageDigest.isEqual(HexFormat.of().parseHex(token.substring(separator+1)),mac(actor.id(),actual,expiration)),
                "preview evidence changed; preview again");
        return new Confirmed(actual,actor.id(),expiration);
    }
}
