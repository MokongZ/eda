import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.platform.ReferenceHttpTargetV2;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/** Actual Java platform planner and local binary HTTP wire to two independent SQLite DB lanes. */
public class PlatformHttpIntegrationSmoke {
    static int checks;
    static void check(boolean b){checks++;if(!b)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){
        try{r.run();}catch(IllegalArgumentException|IllegalStateException expected){checks++;return;}
        throw new AssertionError("expected reject "+(checks+1));
    }
    static ProjectionPayload payload(String value){
        return ProjectionPayload.encode(Map.of("name",new CanonicalTypedValue(Type.STRING,value+"-办公"),
                "nullable",new CanonicalTypedValue(Type.NULL,null),"missing",new CanonicalTypedValue(Type.MISSING,null),
                "bool",new CanonicalTypedValue(Type.BOOLEAN,true),"int",new CanonicalTypedValue(Type.INTEGER,"-9223372036854775809"),
                "decimal",new CanonicalTypedValue(Type.DECIMAL,"-12.34000")));
    }
    static Projection data(String link){
        Key a=Key.resource("catalog","InventoryItem","A"),b=Key.resource("catalog","InventoryItem","B");
        Key r=new Key(Subject.RELATION,"catalog","InventoryItem","A","OUT","related","catalog","InventoryItem","B","L1");
        return new Projection(List.of(new Entry(a,payload("Pen")),new Entry(b,payload("Notebook")),new Entry(r,payload(link))));
    }
    static FullReferenceObservation obs(long ordinal,String rev,Projection p){
        return new FullReferenceObservation("ref-source","inventory","source-v1",ordinal,rev,p);
    }
    static Principal owner(Selection... routes){
        Set<Grant> grants=new HashSet<>();for(Selection s:routes)for(Permission p:Permission.values())grants.add(new Grant(s,p));
        return new Principal("wire-test",grants);
    }
    static Checkpoint finish(Catalog catalog,Principal owner,FrozenRun run,Checkpoint before,long epoch){
        Claim c=run.claim(epoch);catalog.claim(owner,run,c,before);
        for(Batch b:run.manifest().batches()){catalog.apply(owner,run,c,before,b);catalog.apply(owner,run,c,before,b);}
        TerminalEvidence t=catalog.finish(owner,run,c,before);
        check(catalog.observe(owner,run,c).orElseThrow().equals(t));
        return catalog.confirm(owner,run,c,before,TerminalKind.FINISHED).after();
    }
    public static void main(String[] args){
        ReferenceHttpTargetV2 clientA=new ReferenceHttpTargetV2(Integer.parseInt(System.getenv("EDA_REF_PORT_A")),System.getenv("EDA_REF_TOKEN_A"));
        ReferenceHttpTargetV2 clientB=new ReferenceHttpTargetV2(Integer.parseInt(System.getenv("EDA_REF_PORT_B")),System.getenv("EDA_REF_TOKEN_B"));
        AtomicReference<FullReferenceObservation> input=new AtomicReference<>(obs(1,"r1",data("before")));
        SourceRegistration source=new SourceRegistration("ref-source","source-v1",AccessMode.BATCH,Set.of("inventory"),scope->input.get());
        TargetRegistration ta=new TargetRegistration("target-A","target-v1","wire-db","partition-a",clientA);
        TargetRegistration tb=new TargetRegistration("target-B","target-v1","wire-db","partition-b",clientB);
        MapperRegistration identity=new MapperRegistration("map-v1",(k,v)->v);
        Binding a=new Binding(source,"inventory",ta,identity),b=new Binding(source,"inventory",tb,identity);
        Catalog catalog=new Catalog(List.of(a,b));Principal owner=owner(a.selection(),b.selection());
        Checkpoint a0=Checkpoint.initial(a.route()),b0=Checkpoint.initial(b.route());
        FrozenRun aRun=catalog.plan(owner,a.selection(),a0,"a1");
        Claim c1=aRun.claim(1),c2=aRun.claim(2),c3=aRun.claim(3);
        catalog.claim(owner,aRun,c1,a0);
        catalog.apply(owner,aRun,c1,a0,aRun.manifest().batches().get(0));
        catalog.claim(owner,aRun,c2,a0); // adopt the same immutable staged content with higher fence
        rejects(()->catalog.apply(owner,aRun,c1,a0,aRun.manifest().batches().get(0)));
        catalog.apply(owner,aRun,c2,a0,aRun.manifest().batches().get(0));
        Principal revoked=new Principal("wire-test",Set.of(new Grant(a.selection(),Permission.EXECUTE)));
        rejects(()->catalog.finish(revoked,aRun,c2,a0));
        rejects(()->catalog.finish(owner,aRun,c2,a0)); // target commits, then drops first reply
        TerminalEvidence reconciled=catalog.observe(owner,aRun,c3).orElseThrow();
        check(reconciled.receiverEpoch()==2&&reconciled.committedSuccessSequence()==1);
        Principal reconcile=new Principal("wire-operator",Set.of(new Grant(a.selection(),Permission.RECONCILE)));
        rejects(()->catalog.claim(reconcile,aRun,c3,a0));
        Checkpoint a1=catalog.confirm(reconcile,aRun,c3,a0,TerminalKind.FINISHED).after();
        check(a1.successfulSequence()==1);
        check(!a1.route().laneId().equals(b0.route().laneId())&&b0.consumed()==0);

        input.set(obs(2,"r2",data("after relation only")));
        FrozenRun bRun=catalog.plan(owner,b.selection(),b0,"b1");
        rejects(()->clientA.claim(bRun.claim(1))); // wrong configured physical lane
        Checkpoint b1=finish(catalog,owner,bRun,b0,1);
        check(b1.sourceOrdinal()==2&&b1.successfulSequence()==1);

        FrozenRun aAbort=catalog.plan(owner,a.selection(),a1,"a2");
        Claim abortClaim=aAbort.claim(4);
        check(aAbort.manifest().batches().get(0).events().get(0).key().subject()==Subject.RELATION);
        catalog.claim(owner,aAbort,abortClaim,a1);
        catalog.apply(owner,aAbort,abortClaim,a1,aAbort.manifest().batches().get(0));
        TerminalEvidence aborted=catalog.abort(owner,aAbort,abortClaim,a1);
        check(aborted.committedSuccessSequence()==1);
        Checkpoint a2=catalog.confirm(owner,aAbort,abortClaim,a1,TerminalKind.ABORTED).after();
        check(a2.consumed()==2&&a2.successfulSequence()==1&&a2.projection().digest().equals(a1.projection().digest()));
        FrozenRun aRetry=catalog.plan(owner,a.selection(),a2,"a3");
        Checkpoint a3=finish(catalog,owner,aRetry,a2,5);
        check(a3.consumed()==3&&a3.successfulSequence()==3&&a3.sourceOrdinal()==2);

        MapperRegistration mapped=new MapperRegistration("map-v2",(key,value)->payload("mapped-"+key.id()));
        Binding aNew=new Binding(source,"inventory",ta,mapped);
        Catalog remap=new Catalog(List.of(aNew,b));
        FrozenRun aMapping=remap.plan(owner,a.selection(),a3,"a4");
        Checkpoint a4=finish(remap,owner,aMapping,a3,6);
        check(a4.mappingVersion().equals("map-v2")&&a4.successfulSequence()==4);
        FrozenRun aNoop=remap.plan(owner,a.selection(),a4,"a5");
        check(aNoop.manifest().batches().isEmpty());
        Checkpoint a5=finish(remap,owner,aNoop,a4,7);
        check(a5.projection().digest().equals(a4.projection().digest())&&a5.successfulSequence()==5);

        // Forged exact wire plan with wrong old target digest is rejected by receiver CAS.
        Plan bad=new Plan(b.route(),"source-v1","target-v1","map-v1","3:r3","a".repeat(64),
                b1.successfulSequence(),"f".repeat(64),"f".repeat(64));
        Claim drift=new Claim(new Manifest(bad,2,"bad",List.of()),2);
        rejects(()->clientB.claim(drift));
        check(clientA.terminal(c3).isPresent());
        System.out.println("Java HTTP integration checks="+checks);
        System.out.println("targetA="+a5.projection().digest());
        System.out.println("targetB="+b1.projection().digest());
    }
}
