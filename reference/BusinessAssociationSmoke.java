import com.eda.product.BusinessAssociation;
import com.eda.product.BusinessAssociation.*;
import com.eda.product.BusinessAssociation.Vector;
import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.*;
import java.time.*;
import java.util.*;

public final class BusinessAssociationSmoke {
    static int checks;
    static final Instant NOW=Instant.parse("2026-12-31T00:00:00Z");
    static final SourceSpec ITEMS=new SourceSpec("erp-inventory","store","a".repeat(64));
    static final SourceSpec SUPPLIERS=new SourceSpec("supplier-directory","store","b".repeat(64));
    static final SourceSpec OTHER=new SourceSpec("erp-other","other","c".repeat(64));
    static final String COVERAGE="d".repeat(64);
    static final EvidenceVerifier VERIFIED=new EvidenceVerifier(){
        public boolean verifyCoverage(SourceSpec s,Observation o){return COVERAGE.equals(o.coverageDigest());}
        // Synthetic fixtures only: never use this permissive authority stub in deployed code.
        public boolean verifySourceHistory(SourceSpec s,Observation o){return true;}
        public boolean verifyCoherentEpoch(Model m,Vector v,String epoch){return epoch.startsWith("approved-");}
    };
    static final Field L=new Field("supplierId",Type.STRING),R=new Field("code",Type.STRING);
    static final Model MODEL=model(Cardinality.MANY_TO_ONE,MissingPolicy.QUARANTINE,UnmatchedPolicy.ALLOW_UNMATCHED);
    static void check(boolean ok){checks++;if(!ok)throw new AssertionError("check "+checks);}
    static void throwsArg(Runnable r){try{r.run();throw new AssertionError("expected argument rejection");}catch(IllegalArgumentException yes){checks++;}}
    static CanonicalTypedValue str(String value){return new CanonicalTypedValue(Type.STRING,value);}
    static CanonicalTypedValue integer(int value){return new CanonicalTypedValue(Type.INTEGER,value);}
    static CanonicalTypedValue nil(){return new CanonicalTypedValue(Type.NULL,null);}
    static Entry item(String id,Map<String,CanonicalTypedValue> fields){
        return new Entry(Key.resource("catalog","Item",id),ProjectionPayload.encode(fields));
    }
    static Entry item(String id,String supplier){return item(id,Map.of("supplierId",str(supplier),"name",str("Notebook")));}
    static Entry supplier(String id,Map<String,CanonicalTypedValue> fields){
        return new Entry(Key.resource("catalog","Supplier",id),ProjectionPayload.encode(fields));
    }
    static Entry supplier(String id,String code){return supplier(id,Map.of("code",str(code),"name",str("Office Supplies")));}
    static Model model(Cardinality c,MissingPolicy m,UnmatchedPolicy u){
        Entity left=new Entity(ITEMS,"catalog","Item",List.of(L));
        Entity right=new Entity(SUPPLIERS,"catalog","Supplier",List.of(R));
        return new Model("stock-supplier",List.of(new Rule("supplied-by",left,right,c,m,u)),Duration.ofMinutes(10),Duration.ofMinutes(2));
    }
    static Observation obs(SourceSpec s,long ordinal,String revision,Instant capture,String epoch,String coverage,List<Entry> entries){
        return new Observation(new FullReferenceObservation(s.sourceId(),s.scope(),s.registrationVersion(),ordinal,revision,new Projection(entries)),capture,coverage,epoch);
    }
    static Observation obs(SourceSpec s,long ordinal,String revision,String epoch,List<Entry> entries){
        return obs(s,ordinal,revision,NOW.minusSeconds(30),epoch,COVERAGE,entries);
    }
    static Vector vector(long ordinal,String epoch,List<Entry> items,List<Entry> suppliers){
        return new Vector(List.of(obs(ITEMS,ordinal,"items-"+ordinal,epoch,items),obs(SUPPLIERS,ordinal,"suppliers-"+ordinal,epoch,suppliers)));
    }
    static Evaluation eval(Model m,Vector v,Applicable prior){return BusinessAssociation.evaluate(m,v,prior,NOW,VERIFIED);}
    static Applicable applicable(Evaluation e){check(e instanceof Applicable);return (Applicable)e;}
    static Proposal proposal(Evaluation e){check(e instanceof Proposal);return (Proposal)e;}
    static void quarantined(Evaluation e,Reason reason){check(e instanceof Quarantined&&((Quarantined)e).reason()==reason);}
    public static void main(String[] args){
        var i=List.of(item("I1","S1"),item("I2","S1"));
        var s=List.of(supplier("S1","S1"),supplier("S2","S2"));
        Vector first=vector(1,"approved-1",i,s);
        Applicable a=applicable(eval(MODEL,first,null));
        check(a.complete().size()==2&&a.added().size()==2&&a.removed().isEmpty()&&a.priorDigest()==null);
        check(a.complete().stream().allMatch(e->e.ruleId().equals("supplied-by")&&e.right().key().id().equals("S1")));
        check(a.complete().stream().map(Association::identity).distinct().count()==2);
        Model otherModel=new Model("other-model",List.copyOf(MODEL.rules().values()),MODEL.maxAge(),MODEL.maxSkew());
        Applicable otherResult=applicable(eval(otherModel,first,null));
        check(Collections.disjoint(a.complete().stream().map(Association::identity).toList(),
                otherResult.complete().stream().map(Association::identity).toList()));
        // Repeat identical vector: deterministic output and state, no redundant edges.
        Applicable same=applicable(eval(MODEL,first,a));
        check(same.added().isEmpty()&&same.removed().isEmpty()&&same.stateDigest().equals(a.stateDigest()));
        check(same.priorDigest().equals(a.stateDigest()));
        Vector reversed=new Vector(List.of(obs(SUPPLIERS,1,"suppliers-1","approved-1",List.of(s.get(1),s.get(0))),
                obs(ITEMS,1,"items-1","approved-1",List.of(i.get(1),i.get(0)))));
        check(first.digest().equals(reversed.digest()));
        check(applicable(eval(MODEL,reversed,null)).stateDigest().equals(a.stateDigest()));
        // Coherent supplier change produces one removal and one addition.
        Vector changed=vector(2,"approved-2",List.of(item("I1","S2"),item("I2","S1")),s);
        Applicable b=applicable(eval(MODEL,changed,a));
        check(b.complete().size()==2&&b.added().size()==1&&b.removed().size()==1);
        check(b.added().get(0).right().key().id().equals("S2"));
        check(b.removed().get(0).right().key().id().equals("S1"));
        check(b.priorDigest().equals(a.stateDigest()));
        // Same-looking display name but nonmatching supplier code cannot create edge.
        Applicable noMatch=applicable(eval(MODEL,vector(3,"approved-3",List.of(item("I1","not-present")),s),b));
        check(noMatch.complete().isEmpty()&&noMatch.removed().size()==2);
        // Async: no applied graph, no destructive list. Only addition proposal + missing count.
        Proposal async=proposal(eval(MODEL,vector(2,null,List.of(item("I1","S2")),s),a));
        check(async.proposedAdditions().size()==1&&async.unconfirmedAbsences()==2);
        check(proposal(eval(MODEL,vector(2,"unverified-epoch",List.of(),s),a)).unconfirmedAbsences()==2);
        Vector mismatch=new Vector(List.of(obs(ITEMS,2,"items-2","approved-2",List.of()),
                obs(SUPPLIERS,2,"suppliers-2","approved-3",s)));
        check(proposal(eval(MODEL,mismatch,a)).unconfirmedAbsences()==2);
        // Same source ordinal + changed projection/revision/proof/epoch is quarantined.
        quarantined(eval(MODEL,vector(1,"approved-1",List.of(),s),a),Reason.SAME_ORDINAL_DRIFT);
        quarantined(eval(MODEL,vector(1,"approved-2",i,s),a),Reason.SAME_ORDINAL_DRIFT);
        quarantined(eval(MODEL,first,b),Reason.SOURCE_REGRESSION);
        Vector reused=new Vector(List.of(obs(ITEMS,2,"items-1","approved-2",i),obs(SUPPLIERS,2,"suppliers-2","approved-2",s)));
        quarantined(eval(MODEL,reused,a),Reason.REVISION_REUSED);
        // A non-adjacent historical revision relabelled at ordinal 3 passes adjacent-only
        // checks against b. Real orchestration must refuse unless exact authoritative
        // history record matches all observation evidence. Here the fake trusted verifier
        // represents that prior authenticated record and rejects the relabelled replay.
        var seen=first.observations().get(ITEMS.identity());
        EvidenceVerifier history=new EvidenceVerifier(){
            public boolean verifyCoverage(SourceSpec spec,Observation o){return VERIFIED.verifyCoverage(spec,o);}
            public boolean verifySourceHistory(SourceSpec spec,Observation o){
                if(!spec.equals(ITEMS))return true;
                if(o.data().revision().equals(seen.data().revision()))return o.evidenceDigest().equals(seen.evidenceDigest());
                return true;
            }
            public boolean verifyCoherentEpoch(Model m,Vector v,String epoch){return true;}
        };
        Vector staleRelabel=new Vector(List.of(obs(ITEMS,3,"items-1","approved-3",i),
                obs(SUPPLIERS,3,"suppliers-3","approved-3",s)));
        quarantined(BusinessAssociation.evaluate(MODEL,staleRelabel,b,NOW,history),Reason.SOURCE_HISTORY_UNVERIFIED);
        // Same ordinal/contents and relabelled newer capture timestamp is also refused
        // by exact authority-history verification (without trusting client timestamps).
        Vector fakeCapture=new Vector(List.of(obs(ITEMS,1,"items-1",NOW.minusSeconds(1),"approved-1",COVERAGE,i),
                obs(SUPPLIERS,1,"suppliers-1","approved-1",s)));
        quarantined(BusinessAssociation.evaluate(MODEL,fakeCapture,a,NOW,history),Reason.SOURCE_HISTORY_UNVERIFIED);
        check(BusinessAssociation.evaluate(MODEL,first,a,NOW,history) instanceof Applicable);

        Vector onlyOne=new Vector(List.of(obs(ITEMS,2,"items-2","approved-2",i)));
        quarantined(eval(MODEL,onlyOne,a),Reason.WRONG_SOURCE_VECTOR);
        Vector extra=new Vector(List.of(obs(ITEMS,2,"items-2","approved-2",i),obs(SUPPLIERS,2,"suppliers-2","approved-2",s),
                obs(OTHER,1,"other-1","approved-2",List.of())));
        quarantined(eval(MODEL,extra,a),Reason.WRONG_SOURCE_VECTOR);
        SourceSpec drift=new SourceSpec(ITEMS.sourceId(),ITEMS.scope(),"e".repeat(64));
        Vector registration=new Vector(List.of(obs(drift,2,"items-2","approved-2",i),obs(SUPPLIERS,2,"suppliers-2","approved-2",s)));
        quarantined(eval(MODEL,registration,a),Reason.SOURCE_REGISTRATION_CHANGED);
        Vector wrongCoverage=new Vector(List.of(obs(ITEMS,2,"items-2",NOW.minusSeconds(30),"approved-2","f".repeat(64),i),
                obs(SUPPLIERS,2,"suppliers-2","approved-2",s)));
        quarantined(eval(MODEL,wrongCoverage,a),Reason.COVERAGE_UNVERIFIED);
        Vector late=new Vector(List.of(obs(ITEMS,2,"items-2",NOW.minus(Duration.ofMinutes(11)),"approved-2",COVERAGE,i),obs(SUPPLIERS,2,"suppliers-2","approved-2",s)));
        quarantined(eval(MODEL,late,null),Reason.STALE_OR_FUTURE);
        Vector future=new Vector(List.of(obs(ITEMS,2,"items-2",NOW.plusSeconds(1),"approved-2",COVERAGE,i),obs(SUPPLIERS,2,"suppliers-2","approved-2",s)));
        quarantined(eval(MODEL,future,null),Reason.STALE_OR_FUTURE);
        Vector skew=new Vector(List.of(obs(ITEMS,2,"items-2",NOW.minusSeconds(200),"approved-2",COVERAGE,i),obs(SUPPLIERS,2,"suppliers-2","approved-2",s)));
        quarantined(eval(MODEL,skew,null),Reason.EXCESSIVE_SKEW);
        // Wrong types are not coerced, and duplicate candidate keys are quarantined atomically.
        quarantined(eval(MODEL,vector(2,"approved-2",List.of(item("I1",Map.of("supplierId",integer(1)))),s),null),Reason.TYPE_MISMATCH);
        quarantined(eval(MODEL,vector(2,"approved-2",i,List.of(supplier("S1-A","S1"),supplier("S1-B","S1"))),null),Reason.CARDINALITY_CONFLICT);
        quarantined(eval(MODEL,vector(2,"approved-2",List.of(item("I1",Map.of())),s),null),Reason.MISSING_MATCH_KEY);
        quarantined(eval(MODEL,vector(2,"approved-2",List.of(item("I1",Map.of("supplierId",nil()))),s),null),Reason.MISSING_MATCH_KEY);
        Model allow=model(Cardinality.MANY_TO_ONE,MissingPolicy.ALLOW_UNMATCHED,UnmatchedPolicy.ALLOW_UNMATCHED);
        check(applicable(eval(allow,vector(2,"approved-2",List.of(item("I1",Map.of("supplierId",nil()))),s),null)).complete().isEmpty());
        quarantined(eval(allow,first,a),Reason.PRIOR_MODEL_CHANGED);
        Model strict=model(Cardinality.ONE_TO_ONE,MissingPolicy.QUARANTINE,UnmatchedPolicy.ALLOW_UNMATCHED);
        quarantined(eval(strict,first,null),Reason.CARDINALITY_CONFLICT);
        Model all=model(Cardinality.MANY_TO_ONE,MissingPolicy.QUARANTINE,UnmatchedPolicy.QUARANTINE);
        quarantined(eval(all,first,null),Reason.UNMATCHED);
        Model reverse=model(Cardinality.ONE_TO_MANY,MissingPolicy.QUARANTINE,UnmatchedPolicy.ALLOW_UNMATCHED);
        check(applicable(eval(reverse,vector(2,"approved-2",List.of(item("I1","S1")),List.of(supplier("S1A","S1"),supplier("S1B","S1"))),null)).complete().size()==2);
        // Composite field order and exact type participate; differing region avoids same sku cross-match.
        var left=new Entity(ITEMS,"catalog","Item",List.of(L,new Field("region",Type.STRING)));
        var right=new Entity(SUPPLIERS,"catalog","Supplier",List.of(R,new Field("zone",Type.STRING)));
        Model compound=new Model("compound",List.of(new Rule("region-supplier",left,right,Cardinality.MANY_TO_ONE,
                MissingPolicy.QUARANTINE,UnmatchedPolicy.ALLOW_UNMATCHED)),Duration.ofMinutes(10),Duration.ofMinutes(2));
        var li=List.of(item("I1",Map.of("supplierId",str("S1"),"region",str("A"))),item("I2",Map.of("supplierId",str("S1"),"region",str("B"))));
        var rr=List.of(supplier("S1A",Map.of("code",str("S1"),"zone",str("A"))),supplier("S1B",Map.of("code",str("S1"),"zone",str("B"))));
        Applicable compoundResult=applicable(eval(compound,vector(1,"approved-1",li,rr),null));
        check(compoundResult.complete().size()==2&&compoundResult.complete().stream().allMatch(e->e.right().key().id().endsWith(e.left().key().id().equals("I1")?"A":"B")));
        // Immutability and input validation.
        throwsArg(()->new Vector(List.of(obs(ITEMS,1,"a","approved-1",i),obs(ITEMS,1,"a","approved-1",i))));
        throwsArg(()->new Entity(ITEMS,"catalog","Item",List.of(L,L)));
        throwsArg(()->new Rule("bad",left,new Entity(SUPPLIERS,"catalog","Supplier",List.of(R)),Cardinality.ONE_TO_ONE,MissingPolicy.QUARANTINE,UnmatchedPolicy.QUARANTINE));
        throwsArg(()->new Field("unknown",Type.NULL));
        try{compoundResult.complete().clear();throw new AssertionError("mutable applied edges");}catch(UnsupportedOperationException yes){checks++;}
        // Bound cross-product/edge count across multiple rules (no large materialization).
        List<Rule> rules=new ArrayList<>();
        for(int n=0;n<32;n++)rules.add(new Rule("rule-"+n,new Entity(ITEMS,"catalog","Item",List.of(L)),
            new Entity(SUPPLIERS,"catalog","Supplier",List.of(R)),Cardinality.MANY_TO_ONE,MissingPolicy.QUARANTINE,UnmatchedPolicy.ALLOW_UNMATCHED));
        var many=new ArrayList<Entry>();for(int n=0;n<400;n++)many.add(item("I"+n,"S1"));
        var bounded=new Model("bounded",rules,Duration.ofMinutes(10),Duration.ofMinutes(2));
        quarantined(eval(bounded,vector(1,"approved-1",many,s),null),Reason.BUDGET_EXCEEDED);
        System.out.println("BusinessAssociationSmoke checks="+checks+"; pure typed matching and provenance candidates only; no production/source authority or durable delivery");
    }
}
