import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.platform.*;
import com.eda.platform.PlatformPlanningV2.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import javax.sql.DataSource;

/** Guarded disposable Pg end-to-end request-service harness, never production. */
public class PlatformP6PgAcceptance {
    private static int checks;
    static void check(boolean ok){checks++;if(!ok)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){try{r.run();}catch(IllegalArgumentException|IllegalStateException expected){checks++;return;}throw new AssertionError("expected rejection");}
    static final String KEY1="request-key-000001",KEY2="request-key-000002",KEY3="request-key-000003";
    static String digest(String key){var d=new ReceiverProtocol.Digester("eda-v2-request-key");d.add(key);return d.finish();}
    static void migrate(DataSource ds,Path ddl)throws Exception{
        try(Connection c=ds.getConnection()){
            c.setAutoCommit(false);
            try{
                StringBuilder script=new StringBuilder();
                for(String line:Files.readAllLines(ddl))if(!line.stripLeading().startsWith("--"))script.append(line).append('\n');
                for(String sql:script.toString().split(";"))if(!sql.isBlank())PlatformPgAcceptance.sql(c,sql);
                c.commit();
            }catch(Exception|Error e){c.rollback();throw e;}
        }
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=2)throw new IllegalArgumentException("trusted P5/P6 DDL paths required");
        var ds=new PlatformPgAcceptance.LocalTestDataSource(PlatformPgAcceptance.env("EDA_REF_PG_URL"),
                PlatformPgAcceptance.env("EDA_REF_PG_USER"),PlatformPgAcceptance.env("EDA_REF_PG_PASSWORD"));
        var transport=new ReferenceHttpTargetV2(Integer.parseInt(PlatformPgAcceptance.env("EDA_REF_PG_TARGET_PORT")),
                PlatformPgAcceptance.env("EDA_REF_PG_TARGET_TOKEN"));
        var target=new TargetRegistration("pg-target",PlatformPgAcceptance.TV,"pg-sqlite-ref","p1",transport);
        AtomicInteger reads=new AtomicInteger();AtomicBoolean unavailable=new AtomicBoolean(true);
        ReferenceSource reader=scope->{
            reads.incrementAndGet();
            if(unavailable.get())throw new IllegalStateException("synthetic source unavailable");
            return new FullReferenceObservation("pg-source",scope,PlatformPgAcceptance.SV,1,"r1",PlatformPgAcceptance.sourceProjection());
        };
        Binding binding=PlatformPgAcceptance.binding(target,PlatformPgAcceptance.M1,PlatformPgAcceptance.source(reader));
        Selection selection=binding.selection();Catalog catalog=new Catalog(List.of(binding));
        Principal owner=PlatformPgAcceptance.owner(selection);
        PlatformPgAcceptance.provision(ds,binding.route(),Path.of(args[0]));
        migrate(ds,Path.of(args[1]));
        var ledger=new JdbcPlatformLedger(ds);ledger.requireP6();ledger.validateBinding(binding);
        var service=new PlatformRunServiceV2(catalog,ledger);
        // Source unavailable after durable reservation; another key must not read source.
        rejects(()->service.accept(selection,KEY1,()->owner));check(reads.get()==1);
        var first=service.statusByKey(selection,KEY1,()->owner);check(first.state().equals("RESERVED")&&first.sequence()==1);
        check(service.pending(selection,()->owner).orElseThrow().runId().equals(first.runId()));
        rejects(()->service.accept(selection,KEY2,()->owner));check(reads.get()==1);
        // Late stale planner may have read while cancellation happened; cannot freeze replacement slot.
        unavailable.set(false);
        var oldReservation=ledger.requestByKey(binding.route(),owner.id(),digest(KEY1));
        var stale=catalog.plan(owner,selection,ledger.loadCheckpoint(binding.route()),oldReservation.runId());
        var cancelled=service.cancel(selection,first.runId(),1,()->owner);check(cancelled.state().equals("CANCELLED"));
        check(ledger.loadCheckpoint(binding.route()).consumed()==0);
        check(service.accept(selection,KEY1,()->owner).state().equals("CANCELLED"));
        rejects(()->ledger.freezeReserved(stale,oldReservation));
        rejects(()->ledger.freeze(stale,oldReservation.runId()));
        // Revocation after observation cannot publish plan.
        AtomicInteger authCalls=new AtomicInteger();Principal denied=new Principal(owner.id(),Set.of());
        rejects(()->service.accept(selection,KEY2,()->authCalls.getAndIncrement()==0?owner:denied));
        var second=service.statusByKey(selection,KEY2,()->owner);
        check(second.state().equals("RESERVED")&&!second.runId().equals(first.runId()));
        // Same key retry freezes exactly once; restarts/duplicate accept never read source again.
        var accepted=service.accept(selection,KEY2,()->owner);check(accepted.state().equals("FROZEN")&&accepted.sequence()==1);
        int afterFreeze=reads.get();
        var reopened=new PlatformRunServiceV2(catalog,new JdbcPlatformLedger(ds));
        check(reopened.accept(selection,KEY2,()->owner).runId().equals(accepted.runId())&&reads.get()==afterFreeze);
        rejects(()->reopened.accept(selection,KEY3,()->owner));check(reads.get()==afterFreeze);
        Principal other=new Principal("different-actor",owner.grants());
        rejects(()->reopened.resume(selection,accepted.runId(),1,PlatformResumeCoordinatorV2.Mode.EXECUTE,()->other));
        rejects(()->reopened.resume(selection,first.runId(),1,PlatformResumeCoordinatorV2.Mode.EXECUTE,()->owner));
        var done=reopened.resume(selection,accepted.runId(),1,PlatformResumeCoordinatorV2.Mode.EXECUTE,()->owner);
        check(done.state().equals("TERMINAL")&&"FINISHED".equals(done.terminalKind()));
        check(reopened.accept(selection,KEY2,()->owner).receiptId().equals(done.receiptId()));
        check(reads.get()==afterFreeze&&ledger.loadCheckpoint(binding.route()).successfulSequence()==1);
        var noOp=reopened.accept(selection,KEY3,()->owner);check(noOp.sequence()==2);
        check(reopened.resume(selection,noOp.runId(),2,PlatformResumeCoordinatorV2.Mode.EXECUTE,()->owner).terminalKind().equals("FINISHED"));
        check(ledger.loadCheckpoint(binding.route()).successfulSequence()==2);
        System.out.println("P6 PostgreSQL request service acceptance checks="+checks);
        System.out.println("projection="+ledger.loadCheckpoint(binding.route()).projection().digest());
    }
}
