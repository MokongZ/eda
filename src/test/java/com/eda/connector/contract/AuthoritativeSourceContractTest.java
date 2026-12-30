package com.eda.connector.contract;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class AuthoritativeSourceContractTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp;
    private static final AuthoritativeSourceContract.Capability FULL=new AuthoritativeSourceContract.Capability(true,true,true,false,false,false);
    private static final varHolder H = new varHolder();
    private static final class varHolder {
        final AuthoritativeSourceContract.CoverageKey resource=new AuthoritativeSourceContract.CoverageKey("c",AuthoritativeSourceContract.CoverageKind.RESOURCE);
        final AuthoritativeSourceContract.CoverageKey relation=new AuthoritativeSourceContract.CoverageKey("c",AuthoritativeSourceContract.CoverageKind.RELATION);
        final AuthoritativeSourceContract.Plan plan=new AuthoritativeSourceContract.Plan("p","ds","scope","cfg","connector",FULL,AuthoritativeSourceContract.Semantics.FULL_SNAPSHOT,
                AuthoritativeSourceContract.Semantics.FULL_SNAPSHOT,Set.of(resource,relation),null);
    }
    private AuthoritativeSourceContract.Receipt receipt(Map<AuthoritativeSourceContract.CoverageKey,List<AuthoritativeSourceContract.PageProof>> coverage,
                                                         String permissionEnd,boolean complete){
        return new AuthoritativeSourceContract.Receipt("p","ds","scope","cfg",AuthoritativeSourceContract.Semantics.FULL_SNAPSHOT,
                "revision","revision","perm",permissionEnd,AuthoritativeSourceContract.Consistency.SOURCE_SNAPSHOT_VERSION,
                Instant.EPOCH,Instant.EPOCH.plusSeconds(1),coverage,
                List.of(new AuthoritativeSourceContract.PartProof("part_0.json",100,1,"0".repeat(64))),2,"1".repeat(64),
                1,0,null,null,complete,List.of(),"adapter-evidence");
    }
    @Test
    void fullRequiresTrustedIdentityCompleteCoveragePermissionsAndChain(){
        var page=new AuthoritativeSourceContract.PageProof(0,null,null,1,true);
        var empty=new AuthoritativeSourceContract.PageProof(0,null,null,0,true);
        var coverage=Map.of(H.resource,List.of(page),H.relation,List.of(empty));
        // Synthetic evidence verifier in unit test ONLY; not a production implementation.
        var verified=AuthoritativeSourceContract.verify(H.plan,receipt(coverage,"perm",true),"connector",(p,r,a)->FULL);
        assertEquals(1,verified.receipt().resourceCount());
        assertThrows(IllegalArgumentException.class,()->AuthoritativeSourceContract.verify(H.plan,receipt(coverage,"perm",true),"unknown",(p,r,a)->FULL));
        assertThrows(IllegalArgumentException.class,()->AuthoritativeSourceContract.verify(H.plan,receipt(coverage,"perm",true),"connector",null));
        assertThrows(IllegalArgumentException.class,()->AuthoritativeSourceContract.verify(H.plan,receipt(Map.of(H.resource,List.of(page)),"perm",true),"connector",(p,r,a)->FULL));
        assertThrows(IllegalArgumentException.class,()->AuthoritativeSourceContract.verify(H.plan,receipt(coverage,"different",true),"connector",(p,r,a)->FULL));
        assertThrows(IllegalArgumentException.class,()->AuthoritativeSourceContract.verify(H.plan,receipt(coverage,"perm",false),"connector",(p,r,a)->FULL));
        var gap=Map.of(H.resource,List.of(new AuthoritativeSourceContract.PageProof(1,null,null,1,true)),H.relation,List.of(empty));
        assertThrows(IllegalArgumentException.class,()->AuthoritativeSourceContract.verify(H.plan,receipt(gap,"perm",true),"connector",(p,r,a)->FULL));
        assertThrows(IllegalArgumentException.class,()->AuthoritativeSourceContract.verify(H.plan,receipt(coverage,"perm",true),"connector",(p,r,a)->null));
    }
    @Test
    void deltaFallsBackUnlessDeletionCursorAndCoverageAreVerified(){
        assertEquals(AuthoritativeSourceContract.Semantics.FULL_SNAPSHOT, AuthoritativeSourceContract.select(
                new AuthoritativeSourceContract.Capability(true,true,true,true,true,false),AuthoritativeSourceContract.Semantics.SOURCE_DELTA));
        assertThrows(IllegalArgumentException.class,()->AuthoritativeSourceContract.select(
                new AuthoritativeSourceContract.Capability(true,false,true,true,true,true),AuthoritativeSourceContract.Semantics.FULL_SNAPSHOT));
    }
    @Test
    void directDeltaPlanCannotBypassCapabilitiesAndValidCursorMustMatch(){
        var cap=new AuthoritativeSourceContract.Capability(true,true,true,true,true,true);
        var badCap=new AuthoritativeSourceContract.Capability(true,true,true,true,true,false);
        var key=H.resource;
        var delta=new AuthoritativeSourceContract.Plan("p","ds","scope","cfg","connector",cap,
                AuthoritativeSourceContract.Semantics.SOURCE_DELTA,AuthoritativeSourceContract.Semantics.SOURCE_DELTA,Set.of(key),"start");
        var bypass=new AuthoritativeSourceContract.Plan("p","ds","scope","cfg","connector",badCap,
                AuthoritativeSourceContract.Semantics.SOURCE_DELTA,AuthoritativeSourceContract.Semantics.SOURCE_DELTA,Set.of(key),"start");
        var receipt=new AuthoritativeSourceContract.Receipt("p","ds","scope","cfg",AuthoritativeSourceContract.Semantics.SOURCE_DELTA,
                "revision","revision","perm","perm",AuthoritativeSourceContract.Consistency.SOURCE_SNAPSHOT_VERSION,
                Instant.EPOCH,Instant.EPOCH.plusSeconds(1),Map.of(key,List.of(new AuthoritativeSourceContract.PageProof(0,null,null,1,true))),
                List.of(new AuthoritativeSourceContract.PartProof("part_0.json",100,1,"0".repeat(64))),2,"1".repeat(64),
                1,0,"start","next",true,List.of(),"adapter-evidence");
        assertEquals("next",AuthoritativeSourceContract.verify(delta,receipt,"connector",(p,r,a)->cap).receipt().nextSourceCursor());
        assertThrows(IllegalArgumentException.class,()->AuthoritativeSourceContract.verify(bypass,receipt,"connector",(p,r,a)->badCap));
        assertThrows(IllegalArgumentException.class,()->AuthoritativeSourceContract.verify(delta,receipt,"connector",(p,r,a)->badCap));
        var wrong=new AuthoritativeSourceContract.Plan("p","ds","scope","cfg","connector",cap,
                AuthoritativeSourceContract.Semantics.SOURCE_DELTA,AuthoritativeSourceContract.Semantics.SOURCE_DELTA,Set.of(key),"wrong");
        assertThrows(IllegalArgumentException.class,()->AuthoritativeSourceContract.verify(wrong,receipt,"connector",(p,r,a)->cap));
    }

    @Test
    void authoritativePublicationRequiresPrivateVerifiedCopyAndRejectsSameLengthMetadataTamper() throws Exception {
        var raw=java.nio.file.Files.createDirectory(temp.resolve("raw"));
        var stage=java.nio.file.Files.createDirectory(temp.resolve("stage"),java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        var destination=java.nio.file.Files.createDirectory(temp.resolve("published"),java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        var file=raw.resolve("part_0.json");
        var metadata=raw.resolve("metadata.json");
        java.nio.file.Files.writeString(file,"[]");
        java.nio.file.Files.writeString(metadata,"{}");
        var sha=java.security.MessageDigest.getInstance("SHA-256");
        String partDigest=java.util.HexFormat.of().formatHex(sha.digest(java.nio.file.Files.readAllBytes(file)));
        String metaDigest=java.util.HexFormat.of().formatHex(sha.digest(java.nio.file.Files.readAllBytes(metadata)));
        var key=H.resource;
        var plan=new AuthoritativeSourceContract.Plan("p","ds","scope","cfg","connector",FULL,
                AuthoritativeSourceContract.Semantics.FULL_SNAPSHOT,AuthoritativeSourceContract.Semantics.FULL_SNAPSHOT,Set.of(key),null);
        var receipt=new AuthoritativeSourceContract.Receipt("p","ds","scope","cfg",AuthoritativeSourceContract.Semantics.FULL_SNAPSHOT,
                "r","r","perm","perm",AuthoritativeSourceContract.Consistency.SOURCE_SNAPSHOT_VERSION,
                Instant.EPOCH,Instant.EPOCH.plusSeconds(1),Map.of(key,List.of(new AuthoritativeSourceContract.PageProof(0,null,null,0,true))),
                List.of(new AuthoritativeSourceContract.PartProof("part_0.json",2,0,partDigest)),2,metaDigest,0,0,null,null,true,List.of(),"evidence");
        var verified=AuthoritativeSourceContract.verify(plan,receipt,"connector",(p,r,a)->FULL);
        assertThrows(NullPointerException.class,()->AuthoritativeSourceContract.verifyAndStage(null,raw,stage,100));
        java.nio.file.Files.writeString(metadata,"[]");
        assertThrows(IllegalArgumentException.class,()->AuthoritativeSourceContract.verifyAndStage(verified,raw,stage,100));
        java.nio.file.Files.writeString(metadata,"{}");
        java.nio.file.Files.writeString(file,"{}");
        assertThrows(IllegalArgumentException.class,()->AuthoritativeSourceContract.verifyAndStage(verified,raw,stage,100));
        java.nio.file.Files.writeString(file,"[]");
        try(var bundle=AuthoritativeSourceContract.verifyAndStage(verified,raw,stage,100)){
            java.nio.file.Files.writeString(file,"{}"); // original source changes AFTER private verified copy
            var published=bundle.publishTo(destination);
            assertEquals("[]",java.nio.file.Files.readString(published.resolve("part_0.json")));
            assertThrows(IllegalStateException.class,()->bundle.publishTo(destination));
        }
    }
}
