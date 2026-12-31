import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.*;
import com.eda.platform.PlatformPlanningV2.*;
import javax.sql.DataSource;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * Future actual PostgreSQL JDBC acceptance. RUN ONLY against an explicitly
 * prepared, EMPTY, disposable localhost database named eda_ref_*.
 * This test intentionally writes synthetic data and v2 schema to that test DB.
 */
public class PlatformPgAcceptance {
    static int checks;
    static final String SV="a".repeat(64),TV="b".repeat(64),M1="c".repeat(64),M2="d".repeat(64);
    static final Duration TTL=Duration.ofSeconds(60);
    static void check(boolean ok){checks++;if(!ok)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){try{r.run();}catch(IllegalArgumentException|IllegalStateException ex){checks++;return;}throw new AssertionError("expected rejection");}
    static String env(String key){String value=System.getenv(key);if(value==null)throw new IllegalArgumentException("missing "+key);return value;}
    static ProjectionPayload value(String v){return ProjectionPayload.encode(Map.of("value",new CanonicalTypedValue(Type.STRING,v)));}
    static Projection sourceProjection(){return new Projection(List.of(new Entry(Key.resource("catalog","Item","A"),value("Pen"))));}
    static Principal owner(Selection s){var grants=new HashSet<Grant>();for(Permission p:Permission.values())grants.add(new Grant(s,p));return new Principal("pg-owner",grants);}
    static void sql(Connection c,String sql,Object... params)throws SQLException{
        try(PreparedStatement p=c.prepareStatement(sql)){
            for(int i=0;i<params.length;i++)p.setObject(i+1,params[i]);p.executeUpdate();
        }
    }
    static final class LocalTestDataSource implements DataSource{
        private final String url,user,password;
        LocalTestDataSource(String url,String user,String password){
            if(!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]{1,5}/eda_ref_[A-Za-z0-9_]{1,40}"))
                throw new IllegalArgumentException("only disposable numeric-localhost eda_ref_* database accepted");
            this.url=url;this.user=user;this.password=password;
        }
        public Connection getConnection()throws SQLException{return DriverManager.getConnection(url,user,password);}
        public Connection getConnection(String u,String p)throws SQLException{throw new SQLFeatureNotSupportedException();}
        public PrintWriter getLogWriter(){return null;}
        public void setLogWriter(PrintWriter w){}
        public void setLoginTimeout(int seconds){}
        public int getLoginTimeout(){return 0;}
        public Logger getParentLogger()throws SQLFeatureNotSupportedException{throw new SQLFeatureNotSupportedException();}
        public <T>T unwrap(Class<T> type)throws SQLException{throw new SQLException("not wrapped");}
        public boolean isWrapperFor(Class<?> type){return false;}
    }
    static void provision(DataSource ds,Route route,Path ddl)throws Exception{
        try(Connection c=ds.getConnection()){
            check("PostgreSQL".equals(c.getMetaData().getDatabaseProductName()));
            c.setAutoCommit(false);
            try{
                try(var s=c.createStatement();var r=s.executeQuery("SELECT current_database(),current_schema()")){
                    check(r.next()&&r.getString(1).matches("eda_ref_[A-Za-z0-9_]{1,40}")&&"public".equals(r.getString(2)));
                }
                try(var s=c.createStatement();var r=s.executeQuery("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='public'")){
                    check(r.next()&&r.getLong(1)==0);
                }
                // The trusted, repository-owned draft only; strip comments and execute controlled DDL.
                var source=new StringBuilder();
                for(String line:Files.readAllLines(ddl))if(!line.stripLeading().startsWith("--"))source.append(line).append('\n');
                for(String statement:source.toString().split(";"))if(!statement.isBlank())sql(c,statement);
                sql(c,"INSERT INTO eda_v2_schema_version VALUES (1,?,clock_timestamp())",JdbcPlatformLedger.SCHEMA_VERSION);
                sql(c,"INSERT INTO eda_v2_source_identity VALUES (?,?)",route.sourceId(),route.accessMode().name());
                sql(c,"INSERT INTO eda_v2_source_registration VALUES (?,?,?,?,?)",route.sourceId(),SV,SV,"synthetic","e".repeat(64));
                sql(c,"INSERT INTO eda_v2_target_identity VALUES (?,?,?)",route.targetId(),route.physicalTargetId(),route.partition());
                sql(c,"INSERT INTO eda_v2_target_registration VALUES (?,?,?,?,?)",route.targetId(),TV,TV,"v2","local-reference-token-ref");
                sql(c,"INSERT INTO eda_v2_route VALUES (?,?,?,?)",route.laneId(),route.sourceId(),route.scopeKey(),route.targetId());
                sql(c,"INSERT INTO eda_v2_mapping_registration VALUES (?,?,?)",route.laneId(),M1,M1);
                sql(c,"INSERT INTO eda_v2_mapping_registration VALUES (?,?,?)",route.laneId(),M2,M2);
                sql(c,"INSERT INTO eda_v2_checkpoint VALUES (?,?,0,0,NULL,NULL,NULL,NULL,NULL,NULL,0,0)",route.laneId(),route.sourceId());
                c.commit();
            }catch(Exception|Error e){c.rollback();throw e;}
        }
    }
    static SourceRegistration source(ReferenceSource source){
        return new SourceRegistration("pg-source",SV,AccessMode.BATCH,Set.of("inventory"),source);
    }
    static Binding binding(TargetRegistration target,String mapping,SourceRegistration source){
        return new Binding(source,"inventory",target,
                new MapperRegistration(mapping,(k,v)->mapping.equals(M1)?v:value("Mapped pen")));
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=1)throw new IllegalArgumentException("trusted v2 DDL file argument required");
        var ds=new LocalTestDataSource(env("EDA_REF_PG_URL"),env("EDA_REF_PG_USER"),env("EDA_REF_PG_PASSWORD"));
        var transport=new ReferenceHttpTargetV2(Integer.parseInt(env("EDA_REF_PG_TARGET_PORT")),env("EDA_REF_PG_TARGET_TOKEN"));
        var target=new TargetRegistration("pg-target",TV,"pg-sqlite-ref","p1",transport);
        var reads=new AtomicInteger();
        ReferenceSource fresh=scope->{reads.incrementAndGet();return new FullReferenceObservation("pg-source",scope,SV,1,"r1",sourceProjection());};
        SourceRegistration trustedSource=source(fresh);
        Binding old=binding(target,M1,trustedSource);Catalog catalog=new Catalog(List.of(old));Selection selection=old.selection();
        Principal owner=owner(selection);
        provision(ds,old.route(),Path.of(args[0]));
        var ledger=new JdbcPlatformLedger(ds);
        Checkpoint zero=ledger.loadCheckpoint(old.route());
        FrozenRun r1=catalog.plan(owner,selection,zero,"pg-batch1");
        ledger.freeze(r1,"pg-run1");ledger.freeze(r1,"pg-run1");check(reads.get()==1);
        check(ledger.loadFrozen(old.route(),1).manifest().equals(r1.manifest()));
        // Post-lock database wall clock, concurrent ownership and expired lease.
        var expired=ledger.acquire(old.route().laneId(),1,Duration.ofSeconds(1));
        Thread.sleep(1300);
        rejects(()->ledger.heartbeat(expired,TTL));
        var pool=Executors.newFixedThreadPool(2);
        try{
            Callable<JdbcPlatformLedger.Lease> attempt=()->{
                try{return ledger.acquire(old.route().laneId(),1,TTL);}catch(IllegalArgumentException|IllegalStateException unavailable){return null;}
            };
            var f1=pool.submit(attempt);var f2=pool.submit(attempt);
            var l1=f1.get();var l2=f2.get();check((l1==null)!=(l2==null));
            ledger.release(l1==null?l2:l1);
        }finally{pool.shutdownNow();}
        // New process-equivalent ledger/catalog with old historical binding and a source
        // that MUST NOT be read during exact frozen recovery.
        var reopened=new JdbcPlatformLedger(ds);
        ReferenceSource forbidden=scope->{throw new AssertionError("historical resume attempted source reread");};
        SourceRegistration restoredSource=source(forbidden);
        Binding historical=binding(target,M1,restoredSource), latest=binding(target,M2,restoredSource);
        Catalog restored=new Catalog(List.of(latest),List.of(historical));
        var orchestrator=new PlatformResumeCoordinatorV2(restored,reopened,()->owner,TTL);
        var actorReads=new AtomicInteger();
        Principal other=owner(selection);
        Principal switched=new Principal("other-owner",other.grants());
        var switching=new PlatformResumeCoordinatorV2(restored,reopened,()->actorReads.getAndIncrement()==0?owner:switched,TTL);
        rejects(()->switching.resume(selection,1,PlatformResumeCoordinatorV2.Mode.EXECUTE));
        var first=orchestrator.resume(selection,1,PlatformResumeCoordinatorV2.Mode.EXECUTE);
        check(first.receipt().kind()==TerminalKind.FINISHED&&reopened.loadCheckpoint(old.route()).successfulSequence()==1&&reads.get()==1);
        check(orchestrator.resume(selection,1,PlatformResumeCoordinatorV2.Mode.EXECUTE).state()==PlatformResumeCoordinatorV2.State.ALREADY_CONFIRMED);
        Binding active=binding(target,M2,trustedSource);
        Catalog activeCatalog=new Catalog(List.of(active),List.of(old));
        Checkpoint prior=reopened.loadCheckpoint(old.route());
        FrozenRun run2=activeCatalog.plan(owner,selection,prior,"pg-batch2");reopened.freeze(run2,"pg-run2");
        Principal abort=new Principal("abort-operator",Set.of(new Grant(selection,Permission.ABORT)));
        var aborter=new PlatformResumeCoordinatorV2(activeCatalog,reopened,()->abort,TTL);
        check(aborter.resume(selection,2,PlatformResumeCoordinatorV2.Mode.ABORT).receipt().kind()==TerminalKind.ABORTED);
        Checkpoint c2=reopened.loadCheckpoint(old.route());check(c2.consumed()==2&&c2.successfulSequence()==1);
        FrozenRun run3=activeCatalog.plan(owner,selection,c2,"pg-batch3");reopened.freeze(run3,"pg-run3");
        var executor=new PlatformResumeCoordinatorV2(activeCatalog,reopened,()->owner,TTL);
        check(executor.resume(selection,3,PlatformResumeCoordinatorV2.Mode.EXECUTE).receipt().kind()==TerminalKind.FINISHED);
        // Receiver already finished; local plan remains pending. Reconcile permission does
        // not allow owner writes or source reads, only exact existing terminal.
        Checkpoint c3=reopened.loadCheckpoint(old.route());
        FrozenRun run4=activeCatalog.plan(owner,selection,c3,"pg-batch4");reopened.freeze(run4,"pg-run4");
        var lease=reopened.acquire(old.route().laneId(),4,TTL);Claim claim=run4.claim(lease.epoch());
        activeCatalog.claim(owner,run4,claim,c3);
        for(Batch batch:run4.manifest().batches())activeCatalog.apply(owner,run4,claim,c3,batch);
        activeCatalog.finish(owner,run4,claim,c3);reopened.release(lease);
        Principal reconcile=new Principal("reconcile-operator",Set.of(new Grant(selection,Permission.RECONCILE)));
        var reconciler=new PlatformResumeCoordinatorV2(activeCatalog,reopened,()->reconcile,TTL);
        check(reconciler.resume(selection,4,PlatformResumeCoordinatorV2.Mode.RECONCILE).receipt().kind()==TerminalKind.FINISHED);
        Checkpoint done=reopened.loadCheckpoint(old.route());
        check(done.consumed()==4&&done.successfulSequence()==4);
        System.out.println("PostgreSQL durable reference acceptance checks="+checks);
        System.out.println("projection="+done.projection().digest());
    }
}
