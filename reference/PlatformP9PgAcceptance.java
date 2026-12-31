import com.eda.product.*;
import com.eda.product.ConnectorProfiles.*;
import com.eda.platform.*;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.delivery.protocol.PlatformWireV2.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.*;
import java.util.*;

/** Guarded disposable PostgreSQL: persisted mapping publication + P6 run across mapping-version change. */
public class PlatformP9PgAcceptance {
    static int checks;
    static void check(boolean ok){checks++;if(!ok)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){try{r.run();}catch(IllegalArgumentException|IllegalStateException expected){checks++;return;}throw new AssertionError("expected rejection");}
    public static void main(String[] args)throws Exception{
        if(args.length!=2)throw new IllegalArgumentException("trusted migrations and fresh private fixture directory required");
        Path root=Path.of(args[1]).toAbsolutePath();
        Files.createDirectory(root,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path src=Files.createDirectory(root.resolve("source"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path dst=root.resolve("target");
        var ds=new PlatformPgAcceptance.LocalTestDataSource(PlatformPgAcceptance.env("EDA_REF_PG_URL"),
                PlatformPgAcceptance.env("EDA_REF_PG_USER"),PlatformPgAcceptance.env("EDA_REF_PG_PASSWORD"));
        PlatformP7PgAcceptance.provision(ds,Path.of(args[0]));
        try(Connection c=ds.getConnection()){
            c.setAutoCommit(false);
            try{PlatformP7PgAcceptance.migrate(c,Path.of(args[0]).resolve("V2-P9B-DRAFT.sql"));c.commit();}
            catch(Exception|Error e){c.rollback();throw e;}
        }
        var enrollment=new Enrollment("src","inventory","dst","csv","file");
        var profiles=new ConnectorProfiles(List.of(
                new Profile("csv",Kind.SOURCE_FILE,"inventory","producer",src.toString(),"r1.bin",null,null,null,null),
                new Profile("file",Kind.TARGET_FILE,null,null,dst.toString(),null,null,null,"local","p1")),
                List.of(new UseGrant("owner","src","inventory","dst","csv","file")),ref->{throw new AssertionError("unexpected secret");});
        var candidate=profiles.authorizeEnrollment("owner",enrollment).binding();
        var raw=MappingPublicationSmoke.projection(" Notebook ");
        Files.write(src.resolve("r1.bin"),PlatformP7PgAcceptance.frame(candidate,raw),StandardOpenOption.CREATE_NEW);
        new ReferenceFileTargetV2(dst,candidate.route(),true);
        rejects(()->new ManagedPlatformRegistry(ds,profiles,false).catalog());
        var registry=new ManagedPlatformRegistry(ds,profiles,true);registry.enroll("owner",enrollment);
        var old=registry.catalogForPrincipal("owner");var selection=candidate.selection();
        var roles=new HashSet<Grant>();for(Permission permission:Permission.values())roles.add(new Grant(selection,permission));
        var actor=new Principal("owner",roles);
        var ledger=new JdbcPlatformLedger(ds);ledger.requireP6();
        var runs=new PlatformRunServiceV2(old,ledger);
        var r1=runs.accept(selection,"request-mapping-0001",()->actor);
        check("FINISHED".equals(runs.resume(selection,r1.runId(),1,PlatformResumeCoordinatorV2.Mode.EXECUTE,()->actor).terminalKind()));
        check(ledger.loadCheckpoint(candidate.route()).projection().digest().equals(raw.digest()));
        var pending=runs.accept(selection,"request-mapping-0002",()->actor);
        var compiled=MappingPublicationSmoke.draft("label");
        var publication=new MappingPublicationService();
        var preview=publication.preview(old,actor,selection,candidate.mappingVersion(),compiled);
        var confirmed=publication.confirm(old,actor,selection,candidate.mappingVersion(),compiled,preview.previewToken());
        rejects(()->registry.publishMapping("owner",selection,candidate.mappingVersion(),compiled,confirmed)); // pending frozen plan
        check("ABORTED".equals(runs.resume(selection,pending.runId(),2,PlatformResumeCoordinatorV2.Mode.ABORT,()->actor).terminalKind()));
        var published=registry.publishMapping("owner",selection,candidate.mappingVersion(),compiled,confirmed);
        check(published.mappingVersion().equals(compiled.digest()));
        rejects(()->runs.accept(selection,"request-mapping-stale-0003",()->actor)); // old catalog cannot start new reservation
        var reopened=new ManagedPlatformRegistry(ds,profiles,true).catalogForPrincipal("owner");
        var active=new PlatformRunServiceV2(reopened,new JdbcPlatformLedger(ds));
        var r3=active.accept(selection,"request-mapping-0003",()->actor);
        check(r3.sequence()==3);
        check("FINISHED".equals(active.resume(selection,r3.runId(),3,PlatformResumeCoordinatorV2.Mode.EXECUTE,()->actor).terminalKind()));
        var projection=compiled.mapping().transform(raw);
        check(ledger.loadCheckpoint(candidate.route()).projection().digest().equals(projection.digest()));
        var actual=new ReferenceFileTargetV2(dst,candidate.route(),false).inspect();check(actual.successful()==3&&actual.projection().digest().equals(projection.digest()));
        check(actual.projection().entries().values().iterator().next().payload().fields().get("label").value().equals("Notebook"));
        check("FINISHED".equals(active.resume(selection,r1.runId(),1,PlatformResumeCoordinatorV2.Mode.EXECUTE,()->actor).terminalKind()));
        var lineage=active.lineage(selection,r3.runId(),3,()->actor);
        check(lineage.evidenceState().equals("VERIFIED_LOCAL_LEDGER")&&lineage.qualityState().equals("NOT_EVALUATED")
                &&lineage.mappingVersion().equals(compiled.digest())&&lineage.nextTargetProjectionDigest().equals(projection.digest())
                &&lineage.receiptId()!=null&&lineage.committedSuccessSequence()==3);
        System.out.println("P9 managed PostgreSQL mapping publication acceptance checks="+checks);
    }
}
