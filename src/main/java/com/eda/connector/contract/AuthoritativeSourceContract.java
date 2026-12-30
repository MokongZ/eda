package com.eda.connector.contract;

import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.io.InputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Authoritative source contract, separate from the legacy fixture connector.
 * No implementation is enabled by default. The adapter must independently verify the
 * source-specific consistency and access evidence before a production plan is admissible.
 */
public final class AuthoritativeSourceContract {
    private AuthoritativeSourceContract() {}
    public enum Semantics { FULL_SNAPSHOT, SOURCE_DELTA }
    public enum CoverageKind { RESOURCE, RELATION }
    public enum Consistency { SOURCE_SNAPSHOT_VERSION, VERIFIED_STABLE_WINDOW }

    public record Capability(boolean full,boolean verifiedCoverage,boolean verifiedConsistency,
                             boolean delta,boolean stableCursor,boolean observableDeletes) {}

    public record CoverageKey(String containerKey,CoverageKind kind) {
        public CoverageKey {nonblank(containerKey);Objects.requireNonNull(kind);}
    }

    public record Plan(String planId,String sourceInstanceId,String scopeFingerprint,String configRevision,
                       String producerSubject,Capability frozenCapability,Semantics requestedSemantics,Semantics semantics,Set<CoverageKey> expectedCoverage,
                       String requestedStartCursor) {
        public Plan {
            nonblank(planId);nonblank(sourceInstanceId);nonblank(scopeFingerprint);
            nonblank(configRevision);nonblank(producerSubject);Objects.requireNonNull(frozenCapability);Objects.requireNonNull(requestedSemantics);Objects.requireNonNull(semantics);
            expectedCoverage=Set.copyOf(expectedCoverage);
            if(expectedCoverage.isEmpty())throw new IllegalArgumentException("coverage must be declared");
            if(semantics==Semantics.SOURCE_DELTA)nonblank(requestedStartCursor);
        }
    }

    public record PageProof(int ordinal,String startCursor,String endCursor,long count,boolean terminal) {
        public PageProof {if(ordinal<0||count<0)throw new IllegalArgumentException("invalid page proof");}
    }
    public record PartProof(String fileName,long byteCount,long recordCount,String sha256) {
        public PartProof {
            if(fileName==null||!fileName.matches("part_(0|[1-9][0-9]{0,8})\\.json")
                    ||byteCount<0||recordCount<0||sha256==null||!sha256.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("invalid part proof");
        }
    }

    public record Receipt(String planId,String sourceInstanceId,String scopeFingerprint,String configRevision,
                          Semantics semantics,String sourceStartRevision,String sourceEndRevision,
                          String permissionStartProof,String permissionEndProof,Consistency consistency,
                          Instant readStarted,Instant readFinished,Map<CoverageKey,List<PageProof>> coverage,
                          List<PartProof> parts,long metadataByteCount,String metadataSha256,long resourceCount,long relationCount,
                          String sourceStartCursor,String nextSourceCursor,boolean complete,List<String> errors,
                          String evidenceReference) {
        public Receipt {
            var immutable=new java.util.LinkedHashMap<CoverageKey,List<PageProof>>();
            coverage.forEach((key,pages)->immutable.put(key,List.copyOf(pages)));
            coverage=Map.copyOf(immutable);
            parts=List.copyOf(parts);errors=List.copyOf(errors);
        }
    }

    /** Must derive from authenticated connector/source evidence, never from user JSON complete=true. */
    @FunctionalInterface
    public interface TrustedEvidenceVerifier {
        /** Return independently verified adapter capabilities, or null if evidence is not trusted. */
        Capability verify(Plan frozenPlan,Receipt receipt,String authenticatedProducer);
    }

    public static final class VerifiedReceipt {
        private final Plan plan;private final Receipt receipt;
        private VerifiedReceipt(Plan plan,Receipt receipt){this.plan=plan;this.receipt=receipt;}
        public Plan plan(){return plan;}public Receipt receipt(){return receipt;}
    }

    public static Semantics select(Capability c,Semantics requested) {
        Objects.requireNonNull(c);Objects.requireNonNull(requested);
        if(!c.verifiedCoverage()||!c.verifiedConsistency())
            throw new IllegalArgumentException("authoritative coverage and consistency are required");
        if(requested==Semantics.SOURCE_DELTA && c.delta()&&c.stableCursor()&&c.observableDeletes())
            return Semantics.SOURCE_DELTA;
        if(c.full())return Semantics.FULL_SNAPSHOT;
        throw new IllegalArgumentException("source has no verified complete extraction path");
    }

    public static VerifiedReceipt verify(Plan plan,Receipt receipt,String authenticatedProducer,
                                  TrustedEvidenceVerifier trustedVerifier) {
        Objects.requireNonNull(plan);Objects.requireNonNull(receipt);
        if(trustedVerifier==null||!Objects.equals(plan.producerSubject(),authenticatedProducer))
            fail("trusted source identity unavailable");
        if(!Objects.equals(plan.planId(),receipt.planId())||!Objects.equals(plan.sourceInstanceId(),receipt.sourceInstanceId())
                ||!Objects.equals(plan.scopeFingerprint(),receipt.scopeFingerprint())
                ||!Objects.equals(plan.configRevision(),receipt.configRevision())||plan.semantics()!=receipt.semantics())
            fail("receipt does not match frozen plan");
        if(receipt.coverage().size()>100_000||receipt.parts().size()>100_000||!receipt.complete()||!receipt.errors().isEmpty()||!receipt.coverage().keySet().equals(plan.expectedCoverage()))
            fail("incomplete coverage");
        if(receipt.readStarted()==null||receipt.readFinished()==null||receipt.readFinished().isBefore(receipt.readStarted())
                ||receipt.consistency()==null||blank(receipt.evidenceReference())
                ||blank(receipt.permissionStartProof())||!receipt.permissionStartProof().equals(receipt.permissionEndProof()))
            fail("permission or reading boundary not proven");
        if(blank(receipt.sourceStartRevision())||!receipt.sourceStartRevision().equals(receipt.sourceEndRevision()))
            fail("source changed during read or revision absent");
        long resources=0,relations=0;
        for(var entry:receipt.coverage().entrySet()){
            List<PageProof> pages=entry.getValue();
            if(pages==null||pages.isEmpty()||pages.size()>100_000)fail("invalid pagination coverage");
            long count=0;String priorEnd=null;
            var seenCursors=new java.util.HashSet<String>();
            for(int i=0;i<pages.size();i++){
                PageProof page=pages.get(i);
                boolean last=i==pages.size()-1;
                if(page.ordinal()!=i||page.terminal()!=last||!Objects.equals(priorEnd,page.startCursor())
                        ||(!last&&(blank(page.endCursor())||!seenCursors.add(page.endCursor())))
                        ||(last&&page.endCursor()!=null))
                    fail("page chain is incomplete or duplicated");
                priorEnd=page.endCursor();count=Math.addExact(count,page.count());
            }
            if(entry.getKey().kind()==CoverageKind.RESOURCE)resources=Math.addExact(resources,count);
            else relations=Math.addExact(relations,count);
        }
        if(resources!=receipt.resourceCount()||relations!=receipt.relationCount()||resources<0||relations<0)
            fail("coverage counts differ");
        var fileNames=new java.util.HashSet<String>();
        long partRecords=0;
        for(PartProof proof:receipt.parts()){
            if(!fileNames.add(proof.fileName()))fail("duplicate part proof");
            partRecords=Math.addExact(partRecords,proof.recordCount());
        }
        for(int i=0;i<receipt.parts().size();i++)if(!fileNames.contains("part_"+i+".json"))fail("missing part proof");
        if(partRecords!=Math.addExact(resources,relations))fail("part count does not match receipt");
        if(plan.semantics()==Semantics.SOURCE_DELTA && (blank(receipt.nextSourceCursor())
                ||!Objects.equals(plan.requestedStartCursor(),receipt.sourceStartCursor())))
            fail("incremental cursor boundary unavailable or mismatched");
        // A trusted adapter must check real source evidence and identity, not simply return
        // receipt.complete(). Without such an implementation, production is disabled.
        Capability actual=trustedVerifier.verify(plan,receipt,authenticatedProducer);
        if(actual==null || !actual.equals(plan.frozenCapability())
                || select(actual,plan.requestedSemantics())!=plan.semantics())
            fail("trusted adapter capability does not authorize frozen extraction semantics");
        if(receipt.metadataByteCount()<1||receipt.metadataSha256()==null||!receipt.metadataSha256().matches("[a-f0-9]{64}"))
            fail("metadata digest and length missing");
        return new VerifiedReceipt(plan,receipt);
    }

    /**
     * A verified receipt alone cannot be published. Copy authenticated bytes into a new private
     * staging directory while hashing; return a capability object owning that exact staged copy.
     * The caller must supply a trusted, OS-private ingestion root, never a source-controlled path.
     */
    public static VerifiedBundle verifyAndStage(VerifiedReceipt receipt,Path raw,Path privateRoot,long maxBytes)throws IOException {
        Objects.requireNonNull(receipt);
        if(maxBytes<1||!Files.isDirectory(raw,LinkOption.NOFOLLOW_LINKS))fail("invalid raw source bundle");
        requirePrivateRoot(privateRoot);
        Set<String> expected=new java.util.HashSet<>();
        expected.add("metadata.json");
        for(PartProof p:receipt.receipt().parts())expected.add(p.fileName());
        try(var files=Files.list(raw)){
            var iterator=files.iterator();
            while(iterator.hasNext()){
                Path p=iterator.next();
                if(!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)||!expected.remove(p.getFileName().toString()))
                    fail("unexpected source file");
            }
        }
        if(!expected.isEmpty())fail("missing declared source files");
        Path stage=Files.createTempDirectory(privateRoot,"verified-",java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        boolean success=false;
        try {
            long total=receipt.receipt().metadataByteCount();
            if(total>Math.min(maxBytes,64L*1024*1024))fail("metadata exceeds quota");
            copyVerified(raw.resolve("metadata.json"),stage.resolve("metadata.json"),total,receipt.receipt().metadataSha256());
            for(PartProof p:receipt.receipt().parts()){
                if(p.byteCount()>maxBytes-total)fail("part bytes exceed budget");
                copyVerified(raw.resolve(p.fileName()),stage.resolve(p.fileName()),p.byteCount(),p.sha256());
                total+=p.byteCount();
            }
            var verified=new VerifiedBundle(receipt,stage);
            success=true;
            return verified;
        } finally {
            if(!success)removeStage(stage);
        }
    }

    private static void requirePrivateRoot(Path root)throws IOException{
        if(!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS))fail("staging root must be a private directory");
        Set<java.nio.file.attribute.PosixFilePermission> permissions;
        try{permissions=Files.getPosixFilePermissions(root,LinkOption.NOFOLLOW_LINKS);}
        catch(UnsupportedOperationException e){throw new IOException("private staging permissions cannot be verified",e);}
        if(permissions.stream().anyMatch(p->p.name().startsWith("GROUP_")||p.name().startsWith("OTHERS_")))
            fail("staging root is not private");
    }
    private static MessageDigest sha(){
        try{return MessageDigest.getInstance("SHA-256");}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    private static void copyVerified(Path source,Path target,long expected,String digest)throws IOException{
        if(!Files.isRegularFile(source,LinkOption.NOFOLLOW_LINKS)||Files.size(source)!=expected)fail("file length mismatched");
        long count=0;MessageDigest md=sha();
        try(InputStream in=Files.newInputStream(source,LinkOption.NOFOLLOW_LINKS);
            var out=Files.newOutputStream(target,java.nio.file.StandardOpenOption.CREATE_NEW)){
            byte[] bytes=new byte[8192];int n;
            while((n=in.read(bytes))!=-1){
                count+=n;if(count>expected)fail("file changed during verified copy");
                md.update(bytes,0,n);out.write(bytes,0,n);
            }
        }
        if(count!=expected||!HexFormat.of().formatHex(md.digest()).equals(digest))fail("file digest mismatch");
    }
    private static void verifyStagedFile(Path file,long expected,String digest)throws IOException{
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)!=expected)fail("private staged file changed");
        long count=0;MessageDigest md=sha();
        try(InputStream in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){
            byte[] bytes=new byte[8192];int n;
            while((n=in.read(bytes))!=-1){count+=n;if(count>expected)fail("private staged file changed");md.update(bytes,0,n);}
        }
        if(count!=expected||!HexFormat.of().formatHex(md.digest()).equals(digest))fail("private staged file digest changed");
    }

    /** Only this privately constructed object may publish the staged copy, never a raw source path.
     *  This helper is single-process only; no production catalog or multi-process GC integration is enabled.
     */
    public static final class VerifiedBundle implements AutoCloseable {
        private final VerifiedReceipt verified;
        private Path stage;
        private VerifiedBundle(VerifiedReceipt verified,Path stage){this.verified=verified;this.stage=stage;}
        public VerifiedReceipt receipt(){return verified;}
        public synchronized Path publishTo(Path privateDestination)throws IOException{
            if(stage==null)throw new IllegalStateException("bundle closed or published");
            requirePrivateRoot(privateDestination);
            Receipt r=verified.receipt();
            var expected=new java.util.HashSet<String>();expected.add("metadata.json");
            for(PartProof p:r.parts())expected.add(p.fileName());
            try(var files=Files.list(stage)){
                var it=files.iterator();while(it.hasNext()){
                    Path file=it.next();if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||!expected.remove(file.getFileName().toString()))fail("unexpected private staged file");
                }
            }
            if(!expected.isEmpty())fail("missing private staged file");
            verifyStagedFile(stage.resolve("metadata.json"),r.metadataByteCount(),r.metadataSha256());
            for(PartProof p:r.parts())verifyStagedFile(stage.resolve(p.fileName()),p.byteCount(),p.sha256());
            var md=sha();
            for(String field:List.of(verified.plan().sourceInstanceId(),verified.plan().scopeFingerprint(),
                    verified.plan().configRevision(),r.metadataSha256())){
                byte[] bytes=field.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                md.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());md.update(bytes);
            }
            for(PartProof p:r.parts().stream().sorted(java.util.Comparator.comparing(PartProof::fileName)).toList())
                md.update(HexFormat.of().parseHex(p.sha256()));
            Path destination=privateDestination.resolve("verified-"+HexFormat.of().formatHex(md.digest()));
            synchronized(AuthoritativeSourceContract.class){
                if(Files.exists(destination,LinkOption.NOFOLLOW_LINKS))fail("verified bundle already exists; reconcile catalog");
                Files.move(stage,destination,java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                stage=null;
            }
            return destination;
        }
        @Override public synchronized void close()throws IOException{
            if(stage!=null){removeStage(stage);stage=null;}
        }
    }
    private static void removeStage(Path stage)throws IOException{
        try(var paths=Files.walk(stage)){
            for(Path p:paths.sorted(java.util.Comparator.reverseOrder()).toList())Files.deleteIfExists(p);
        }
    }

    /** Ordinary read-only adapter interface; no credentials, source writes or proprietary API assumptions. */
    public interface ReadOnlyAdapter {
        Capability capabilities();
        Acquired extract(Plan frozenPlan);
        TrustedEvidenceVerifier evidenceVerifier();
    }
    public record Acquired(Path rawBundle,Receipt receipt) {}

    private static boolean blank(String s){return s==null||s.isBlank();}
    private static void nonblank(String s){if(blank(s)||s.codePoints().anyMatch(cp->Character.isISOControl(cp)||cp>=0xD800&&cp<=0xDFFF))throw new IllegalArgumentException("missing or invalid contract field");}
    private static void fail(String message){throw new IllegalArgumentException(message);}
}
