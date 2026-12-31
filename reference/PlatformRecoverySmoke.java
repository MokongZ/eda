import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.platform.JdbcPlatformLedger.VerifiedFrozen;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

public class PlatformRecoverySmoke {
    static int checks;
    static void check(boolean b){checks++;if(!b)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){try{r.run();}catch(IllegalArgumentException|IllegalStateException e){checks++;return;}throw new AssertionError("expected rejection");}
    static ProjectionPayload value(String v){return ProjectionPayload.encode(Map.of("value",new CanonicalTypedValue(Type.STRING,v)));}
    static final class Transport implements TargetTransport {
        int writes;
        Claim active;
        TerminalEvidence terminal;
        public Optional<TerminalEvidence> terminal(Claim c){return Optional.ofNullable(terminal).filter(t->t.sequence()==c.manifest().sequence());}
        public void claim(Claim c){active=c;writes++;}
        public String apply(Claim c,Batch b){check(c.equals(active));writes++;return b.digest();}
        public TerminalEvidence finish(Claim c){check(c.equals(active));writes++;return terminal=TerminalEvidence.of(c,TerminalKind.FINISHED);}
        public TerminalEvidence abort(Claim c){check(c.equals(active));writes++;return terminal=TerminalEvidence.of(c,TerminalKind.ABORTED);}
    }
    static Principal owner(Selection selection){
        var grants=new HashSet<Grant>();for(Permission p:Permission.values())grants.add(new Grant(selection,p));return new Principal("owner",grants);
    }
    public static void main(String[] args){
        String s="a".repeat(64),t="b".repeat(64),m1="c".repeat(64),m2="d".repeat(64);
        AtomicInteger reads=new AtomicInteger();
        SourceRegistration source=new SourceRegistration("src",s,AccessMode.BATCH,Set.of("scope"),scope->{
            reads.incrementAndGet();return new FullReferenceObservation("src",scope,s,1,"r1",
                    new Projection(List.of(new Entry(Key.resource("catalog","Item","A"),value("before")))));
        });
        Transport transport=new Transport();
        TargetRegistration target=new TargetRegistration("target",t,"physical","partition",transport);
        Binding old=new Binding(source,"scope",target,new MapperRegistration(m1,(k,v)->v));
        Binding latest=new Binding(source,"scope",target,new MapperRegistration(m2,(k,v)->value("after")));
        Catalog first=new Catalog(List.of(old));
        Principal actor=owner(old.selection());Checkpoint initial=Checkpoint.initial(old.route());
        FrozenRun a=first.plan(actor,old.selection(),initial,"run1");
        check(reads.get()==1);
        Catalog missing=new Catalog(List.of(latest));
        rejects(()->missing.checkPermission(actor,a,Permission.EXECUTE));
        TargetRegistration substitutedTarget=new TargetRegistration("target",t,"physical","partition",new Transport());
        Binding substituted=new Binding(source,"scope",substitutedTarget,new MapperRegistration(m2,(k,v)->value("after")));
        rejects(()->new Catalog(List.of(substituted),List.of(old)));
        Catalog retained=new Catalog(List.of(latest),List.of(old));
        retained.checkPermission(actor,a,Permission.EXECUTE);checks++;
        Claim claim=a.claim(1);retained.claim(actor,a,claim,initial);
        for(Batch batch:a.manifest().batches())retained.apply(actor,a,claim,initial,batch);
        retained.finish(actor,a,claim,initial);
        Principal reconcile=new Principal("operator",Set.of(new Grant(a.selection(),Permission.RECONCILE)));
        int writes=transport.writes;
        check(retained.existingTerminal(reconcile,a,claim,Permission.RECONCILE).isPresent());
        Checkpoint baseline=retained.confirm(reconcile,a,claim,initial,TerminalKind.FINISHED).after();
        check(reads.get()==1&&writes==transport.writes);
        rejects(()->retained.claim(reconcile,a,claim,initial));
        FrozenRun b=retained.plan(actor,latest.selection(),baseline,"run2");
        check(reads.get()==2&&b.manifest().plan().mappingVersion().equals(m2));
        Principal abort=new Principal("abort-operator",Set.of(new Grant(b.selection(),Permission.ABORT)));
        Claim bClaim=b.claim(2);
        rejects(()->retained.claim(abort,b,bClaim,baseline));
        retained.claimForAbort(abort,b,bClaim,baseline);
        rejects(()->retained.apply(abort,b,bClaim,baseline,b.manifest().batches().get(0)));
        rejects(()->retained.finish(abort,b,bClaim,baseline));
        retained.abort(abort,b,bClaim,baseline);
        Checkpoint after=retained.confirm(abort,b,bClaim,baseline,TerminalKind.ABORTED).after();
        check(after.consumed()==2&&after.successfulSequence()==1);
        Binding moved=new Binding(source,"scope",new TargetRegistration("target",t,"physical","other-partition",transport),
                new MapperRegistration(m2,(k,v)->v));
        rejects(()->new Catalog(List.of(moved),List.of(old)));
        check(VerifiedFrozen.class.getConstructors().length==0);
        System.out.println("PlatformRecoverySmoke checks="+checks+"; retained in-process binding/control flow only, no JDBC restart executed");
    }
}
