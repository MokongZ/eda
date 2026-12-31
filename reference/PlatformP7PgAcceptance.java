import com.eda.product.*;
import com.eda.product.ConnectorProfiles.*;
import com.eda.platform.*;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.charset.StandardCharsets;
import java.io.*;
import java.sql.*;
import java.security.MessageDigest;
import java.util.*;
import javax.sql.DataSource;

/** Guarded P7-A registry -> P6 service -> actual local file business target, ordinary office supplies only. */
public class PlatformP7PgAcceptance {
    static int checks;
    static void check(boolean ok){checks++;if(!ok)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){try{r.run();}catch(IllegalArgumentException|IllegalStateException expected){checks++;return;}throw new AssertionError("expected rejection");}
    static void migrate(Connection c,Path path)throws Exception{
        var script=new StringBuilder();
        for(String line:Files.readAllLines(path))if(!line.stripLeading().startsWith("--"))script.append(line).append('\n');
        for(String frag:script.toString().split(";"))if(!frag.isBlank())PlatformPgAcceptance.sql(c,frag);
    }
    static void provision(DataSource ds,Path directory)throws Exception{
        try(Connection c=ds.getConnection()){
            c.setAutoCommit(false);
            try{
                check("PostgreSQL".equals(c.getMetaData().getDatabaseProductName()));
                try(var stmt=c.createStatement();var rs=stmt.executeQuery("SELECT current_database(),current_schema()")){
                    check(rs.next()&&rs.getString(1).matches("eda_ref_[A-Za-z0-9_]{1,40}")&&"public".equals(rs.getString(2)));
                }
                try(var stmt=c.createStatement();var rs=stmt.executeQuery("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='public'")){
                    check(rs.next()&&rs.getLong(1)==0);
                }
                migrate(c,directory.resolve("V2-P1-DRAFT.sql"));
                PlatformPgAcceptance.sql(c,"INSERT INTO eda_v2_schema_version VALUES(1,?,clock_timestamp())",JdbcPlatformLedger.SCHEMA_VERSION);
                migrate(c,directory.resolve("V2-P6-DRAFT.sql"));
                migrate(c,directory.resolve("V2-P7A-DRAFT.sql"));
                c.commit();
            }catch(Exception|Error e){c.rollback();throw e;}
        }
    }
    static void text(DataOutputStream out,String s)throws IOException{bytes(out,s.getBytes(StandardCharsets.UTF_8));}
    static void bytes(DataOutputStream out,byte[] b)throws IOException{out.writeInt(b.length);out.write(b);}
    static byte[] frame(Binding b,Projection projection)throws Exception{
        var bodyBytes=new ByteArrayOutputStream();
        try(var body=new DataOutputStream(bodyBytes)){
            text(body,"eda-reference-source-body-v2");text(body,b.route().sourceId());text(body,b.route().scopeKey());text(body,b.sourceVersion());
            body.writeLong(1);text(body,"r1");bytes(body,PlatformStoredCodec.encodeProjection(projection));text(body,projection.digest());
        }
        byte[] raw=bodyBytes.toByteArray();
        var frame=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(frame)){
            text(out,"eda-reference-source-frame-v2");bytes(out,raw);text(out,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw)));
        }
        return frame.toByteArray();
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=2)throw new IllegalArgumentException("trusted migrations directory and new private fixture parent required");
        Path root=Path.of(args[1]).toAbsolutePath();
        Files.createDirectory(root,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path src=Files.createDirectory(root.resolve("source"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path dst=root.resolve("target");
        var ds=new PlatformPgAcceptance.LocalTestDataSource(PlatformPgAcceptance.env("EDA_REF_PG_URL"),
                PlatformPgAcceptance.env("EDA_REF_PG_USER"),PlatformPgAcceptance.env("EDA_REF_PG_PASSWORD"));
        provision(ds,Path.of(args[0]));
        var sourceProfile=new Profile("csv",Kind.SOURCE_FILE,"inventory","producer",src.toString(),"r1.bin",null,null,null,null);
        var targetProfile=new Profile("file",Kind.TARGET_FILE,null,null,dst.toString(),null,null,null,"localstorage","p1");
        var enrollment=new Enrollment("business-source","inventory","business-target","csv","file");
        var profileGrant=new UseGrant("operator","business-source","inventory","business-target","csv","file");
        var profiles=new ConnectorProfiles(List.of(sourceProfile,targetProfile),List.of(profileGrant),ref->{throw new AssertionError("unexpected secret read");});
        var reg=new ManagedPlatformRegistry(ds,profiles);
        check(reg.catalog().currentBindings().isEmpty());
        rejects(()->reg.enroll("other",enrollment));
        check(reg.catalog().currentBindings().isEmpty());
        // Provision only local, controlled reference ordinary business data; not part of enrollment side effects.
        var candidate=profiles.authorizeEnrollment("operator",enrollment).binding();
        var projection=new Projection(List.of(new Entry(Key.resource("catalog","Item","A"),
                ProjectionPayload.encode(Map.of("name",new CanonicalTypedValue(Type.STRING,"Notebook"))))));
        Files.write(src.resolve("r1.bin"),frame(candidate,projection),StandardOpenOption.CREATE_NEW);
        new ReferenceFileTargetV2(dst,candidate.route(),true);
        var accepted=reg.enroll("operator",enrollment);
        check(accepted.equals(reg.enroll("operator",enrollment)));
        check(reg.list("operator",s->true).size()==1);
        check(reg.list("other",s->true).isEmpty());
        check(reg.catalogForPrincipal("other").currentBindings().isEmpty());
        var reopened=new ManagedPlatformRegistry(ds,profiles);
        var catalog=reopened.catalogForPrincipal("operator");
        check(catalog.currentBindings().size()==1&&catalog.currentBindings().get(0).route().equals(candidate.route()));
        Selection s=candidate.selection();
        var grants=new HashSet<Grant>();for(Permission permission:Permission.values())grants.add(new Grant(s,permission));
        var actor=new Principal("operator",grants);
        var ledger=new JdbcPlatformLedger(ds);ledger.requireP6();ledger.validateBinding(candidate);
        var runs=new PlatformRunServiceV2(catalog,ledger);
        var frozen=runs.accept(s,"p7-smoke-key-00001",()->actor);
        check(frozen.state().equals("FROZEN")&&frozen.sequence()==1);
        var done=runs.resume(s,frozen.runId(),frozen.sequence(),PlatformResumeCoordinatorV2.Mode.EXECUTE,()->actor);
        check("FINISHED".equals(done.terminalKind()));
        var cp=ledger.loadCheckpoint(candidate.route());
        var actual=new ReferenceFileTargetV2(dst,candidate.route(),false).inspect();
        check(cp.successfulSequence()==1&&actual.successful()==1&&actual.projection().digest().equals(projection.digest()));
        check(cp.projection().digest().equals(actual.projection().digest()));
        var unauthorized=new PlatformRunServiceV2(reopened.catalogForPrincipal("other"),ledger);
        var other=new Principal("other",grants); // same logical grants, no physical profile authorization
        rejects(()->unauthorized.accept(s,"p7-unauthorized-0001",()->other));
        System.out.println("P7 managed PostgreSQL append-only registry acceptance checks="+checks);
        System.out.println("projection="+actual.projection().digest());
    }
}
