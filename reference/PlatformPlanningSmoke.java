import com.eda.delivery.protocol.PlatformWireV2;
import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

public class PlatformPlanningSmoke {
    static int checks;
    static void check(boolean ok){checks++;if(!ok)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){
        try{r.run();}catch(IllegalArgumentException|IllegalStateException|ArithmeticException|NullPointerException expected){checks++;return;}
        throw new AssertionError("expected rejection "+(checks+1));
    }
    static ProjectionPayload payload(String name){
        return ProjectionPayload.encode(Map.of("description",new CanonicalTypedValue(Type.STRING,name)));
    }
    static Projection state(String a,String link){
        Key ka=Key.resource("catalog","InventoryItem","A"),kb=Key.resource("catalog","InventoryItem","B");
        Key lr=new Key(Subject.RELATION,"catalog","InventoryItem","A","OUT","related","catalog","InventoryItem","B","L1");
        return new Projection(List.of(new Entry(ka,payload(a)),new Entry(kb,payload("Notebook")),new Entry(lr,payload(link))));
    }
    static FullReferenceObservation observation(long ordinal,String rev,Projection p){
        return new FullReferenceObservation("ref-source","inventory","source-v1",ordinal,rev,p);
    }

    /** Test double only: does not persist or authenticate receipts. Real receiver tested separately. */
    static final class TestTransport implements TargetTransport {
        TerminalEvidence receipt; Claim active; int calls;
        public Optional<TerminalEvidence> terminal(Claim c){
            return Optional.ofNullable(receipt).filter(t->t.sequence()==c.manifest().sequence());
        }
        public void claim(Claim c){active=c;calls++;}
        public String apply(Claim c,Batch b){if(!c.equals(active))throw new IllegalArgumentException("not claimed");calls++;return b.digest();}
        public TerminalEvidence finish(Claim c){
            if(!c.equals(active))throw new IllegalArgumentException("not claimed");
            return receipt=TerminalEvidence.of(c,TerminalKind.FINISHED);
        }
        public TerminalEvidence abort(Claim c){return receipt=TerminalEvidence.of(c,TerminalKind.ABORTED);}
    }

    static Principal principal(String name,Selection... routes){
        Set<Grant> grants=new HashSet<>();
        for(Selection s:routes)for(Permission p:Permission.values())grants.add(new Grant(s,p));
        return new Principal(name,grants);
    }
    static Confirmation finish(Catalog catalog,Principal principal,FrozenRun run,Checkpoint before,long epoch){
        Claim claim=run.claim(epoch);
        catalog.claim(principal,run,claim,before);
        for(Batch b:run.manifest().batches())catalog.apply(principal,run,claim,before,b);
        catalog.finish(principal,run,claim,before);
        return catalog.confirm(principal,run,claim,before,TerminalKind.FINISHED);
    }
    static int count(FrozenRun run){return run.manifest().batches().stream().mapToInt(b->b.events().size()).sum();}

    public static void main(String[] args){
        check(Projection.empty().digest().equals(PlatformWireV2.emptyProjectionDigest()));
        AtomicReference<FullReferenceObservation> current=new AtomicReference<>(observation(1,"r1",state("Pen","L1 old")));
        SourceRegistration source=new SourceRegistration("ref-source","source-v1",AccessMode.BATCH,Set.of("inventory"),scope->current.get());
        TestTransport ta=new TestTransport(),tb=new TestTransport();
        TargetRegistration targetA=new TargetRegistration("target-A","target-v1","receiver","p1",ta);
        TargetRegistration targetB=new TargetRegistration("target-B","target-v1","receiver","p2",tb);
        MapperRegistration identity=new MapperRegistration("map-v1",(k,v)->v);
        Binding a=new Binding(source,"inventory",targetA,identity),b=new Binding(source,"inventory",targetB,identity);
        Catalog catalog=new Catalog(List.of(a,b));
        Principal owner=principal("owner",a.selection(),b.selection());
        Principal viewer=new Principal("observer",Set.of(new Grant(a.selection(),Permission.OBSERVE)));
        Checkpoint ca=Checkpoint.initial(a.route()),cb=Checkpoint.initial(b.route());
        check(!a.route().laneId().equals(b.route().laneId()));
        FrozenRun ra=catalog.plan(owner,a.selection(),ca,"full-A"),rb=catalog.plan(owner,b.selection(),cb,"full-B");
        check(count(ra)==3&&count(rb)==3);
        check(ra.manifest().sequence()==1&&rb.manifest().sequence()==1);
        check(ca.successfulSequence()==0&&cb.successfulSequence()==0);
        rejects(()->catalog.plan(owner,a.selection(),cb,"bad-checkpoint"));
        rejects(()->catalog.plan(viewer,a.selection(),ca,"forbidden"));
        rejects(()->catalog.claim(viewer,ra,ra.claim(1),ca));
        Principal reassigned=principal("different-executor",a.selection());
        rejects(()->catalog.claim(reassigned,ra,ra.claim(1),ca));
        Principal revoked=new Principal("owner",Set.of(new Grant(a.selection(),Permission.EXECUTE)));
        rejects(()->catalog.claim(revoked,ra,ra.claim(1),ca));
        Catalog substituted=new Catalog(List.of(new Binding(source,"inventory",targetA,identity)));
        rejects(()->substituted.claim(owner,ra,ra.claim(1),ca));
        rejects(()->catalog.finish(viewer,ra,ra.claim(1),ca));
        rejects(()->catalog.abort(viewer,ra,ra.claim(1),ca));
        check(catalog.observe(viewer,ra,ra.claim(1)).isEmpty());
        rejects(()->catalog.confirm(owner,ra,ra.claim(1),ca,TerminalKind.FINISHED));
        catalog.claim(owner,ra,ra.claim(1),ca);
        for(Batch batch:ra.manifest().batches())catalog.apply(owner,ra,ra.claim(1),ca,batch);
        catalog.finish(owner,ra,ra.claim(1),ca);
        rejects(()->catalog.confirm(revoked,ra,ra.claim(1),ca,TerminalKind.FINISHED));
        Principal reconciler=new Principal("operator",Set.of(new Grant(a.selection(),Permission.RECONCILE)));
        int calls=ta.calls;
        rejects(()->catalog.claim(reconciler,ra,ra.claim(1),ca));
        Confirmation resultA=catalog.confirm(reconciler,ra,ra.claim(1),ca,TerminalKind.FINISHED);
        check(ta.calls==calls);
        rejects(()->catalog.confirm(reconciler,rb,rb.claim(1),cb,TerminalKind.FINISHED));
        Checkpoint a1=resultA.after();
        check(a1.successfulSequence()==1&&a1.sourceOrdinal()==1&&a1.projection().digest().equals(ra.next().digest()));
        check(cb.consumed()==0&&ca.consumed()==0); // no mutation by pure confirmation
        rejects(()->catalog.confirm(owner,ra,ra.claim(1),a1,TerminalKind.FINISHED));

        current.set(observation(2,"r2",state("Pen","relation-only change")));
        FrozenRun ra2=catalog.plan(owner,a.selection(),a1,"delta-A");
        FrozenRun rb2=catalog.plan(owner,b.selection(),cb,"full-B-r2");
        check(count(ra2)==1&&ra2.manifest().batches().get(0).events().get(0).key().subject()==Subject.RELATION);
        check(count(rb2)==3&&rb2.manifest().sequence()==1);
        Checkpoint a2=finish(catalog,owner,ra2,a1,2).after();
        check(a2.successfulSequence()==2&&a2.sourceOrdinal()==2);
        current.set(observation(1,"r1",state("Pen","L1 old")));
        rejects(()->catalog.plan(owner,a.selection(),a2,"stale"));
        current.set(observation(2,"r2",state("different","relation-only change")));
        rejects(()->catalog.plan(owner,a.selection(),a2,"conflict"));
        current.set(observation(3,"r2",state("Pen","relation-only change")));
        rejects(()->catalog.plan(owner,a.selection(),a2,"reuse"));
        current.set(observation(2,"r2",state("Pen","relation-only change")));
        FrozenRun noop=catalog.plan(owner,a.selection(),a2,"noop");
        check(count(noop)==0&&noop.manifest().plan().priorProjectionDigest().equals(noop.next().digest()));

        MapperRegistration v2=new MapperRegistration("map-v2",(k,v)->ProjectionPayload.encode(Map.of("mapped",
                new CanonicalTypedValue(Type.STRING,"new projection"))));
        Catalog remap=new Catalog(List.of(new Binding(source,"inventory",targetA,v2),b));
        FrozenRun mapped=remap.plan(owner,a.selection(),a2,"remap");
        check(count(mapped)==3&&mapped.manifest().plan().mappingVersion().equals("map-v2"));
        check(mapped.manifest().plan().priorProjectionDigest().equals(a2.projection().digest()));
        rejects(()->remap.claim(owner,noop,noop.claim(3),a2)); // frozen mapping changed
        Catalog broken=new Catalog(List.of(new Binding(source,"inventory",targetA,new MapperRegistration("bad",(k,v)->null))));
        rejects(()->broken.plan(owner,a.selection(),a2,"broken"));
        TargetRegistration alias=new TargetRegistration("alias","target-v1","receiver","p1",new TestTransport());
        rejects(()->new Catalog(List.of(a,new Binding(source,"inventory",alias,identity))));
        rejects(()->new Catalog(List.of(a,a)));

        Key lr=new Key(Subject.RELATION,"c","type","a","OUT","related","c","type","b","id");
        rejects(()->new Projection(List.of(new Entry(lr,payload("orphan")))));
        Key only=Key.resource("c","type","a");
        rejects(()->new Projection(List.of(new Entry(only,payload("x")),new Entry(only,payload("y")))));
        Key to=Key.resource("c","type","b");
        Key lr2=new Key(Subject.RELATION,"c","type","b","OUT","related","c","type","a","id");
        rejects(()->new Projection(List.of(new Entry(only,payload("x")),new Entry(to,payload("y")),new Entry(lr,payload("z")),new Entry(lr2,payload("w")))));
        rejects(()->new Checkpoint(a.route(),0,1,0,null,null,null,null,null));
        Checkpoint max=new Checkpoint(a.route(),Long.MAX_VALUE,0,0,null,null,null,null,null);
        rejects(()->catalog.plan(owner,a.selection(),max,"overflow"));

        // Regression: a mapping that expands many tiny ordinary records must stop before retaining an oversize list.
        var tiny=new ArrayList<Entry>();
        for(int i=0;i<200;i++)tiny.add(new Entry(Key.resource("store","Item","item-"+i),ProjectionPayload.encode(Map.of())));
        Projection tinySource=new Projection(tiny);
        SourceRegistration amplifyingSource=new SourceRegistration("amp-source","amp-v1",AccessMode.BATCH,Set.of("inventory"),
                scope->new FullReferenceObservation("amp-source",scope,"amp-v1",1,"r1",tinySource));
        ProjectionPayload large=payload("x".repeat(250000));
        var callsToMap=new java.util.concurrent.atomic.AtomicInteger();
        Binding amplified=new Binding(amplifyingSource,"inventory",targetA,new MapperRegistration("amplify",(k,v)->{
            callsToMap.incrementAndGet();return large;
        }));
        Catalog ampCatalog=new Catalog(List.of(amplified));
        rejects(()->ampCatalog.plan(principal("mapper",amplified.selection()),amplified.selection(),Checkpoint.initial(amplified.route()),"amp"));
        check(callsToMap.get()==com.eda.platform.PlatformPlanningV2.MAX_PROJECTION_PAYLOAD_BYTES/large.size()+1&&callsToMap.get()<tiny.size());
        // Test double abort: no successful baseline movement.
        catalog.claim(owner,noop,noop.claim(3),a2);
        catalog.abort(owner,noop,noop.claim(3),a2);
        Checkpoint a3=catalog.confirm(owner,noop,noop.claim(3),a2,TerminalKind.ABORTED).after();
        check(a3.consumed()==3&&a3.successfulSequence()==2&&a3.projection().digest().equals(a2.projection().digest()));

        current.set(observation(3,"r3",Projection.empty()));
        FrozenRun firstEmpty=catalog.plan(owner,b.selection(),cb,"empty-baseline");
        check(count(firstEmpty)==0&&firstEmpty.manifest().plan().priorProjectionDigest()==null);
        Checkpoint b1=finish(catalog,owner,firstEmpty,cb,1).after();
        check(b1.successfulSequence()==1&&b1.projection()!=null&&b1.projection().digest().equals(PlatformWireV2.emptyProjectionDigest()));
        check(b1.sourceOrdinal()==3&&a3.sourceOrdinal()==2);

        current.set(new FullReferenceObservation("wrong-source","inventory","source-v1",4,"r4",state("x","y")));
        rejects(()->catalog.plan(owner,b.selection(),b1,"wrong-source"));
        System.out.println("PlatformPlanningSmoke checks="+checks+"; fake transport for pure planner/authorization only");
    }
}
