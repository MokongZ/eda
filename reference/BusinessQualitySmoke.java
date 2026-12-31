import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.product.BusinessMetadataV1.*;
import com.eda.product.LowCodeMappingV1;
import com.eda.product.LowCodeMappingV1.*;
import com.eda.product.BusinessQualityV1;
import com.eda.product.BusinessQualityV1.Kind;
import com.eda.product.BusinessQualityV1.Stage;
import com.eda.product.BusinessQualityV1.Severity;
import com.eda.product.BusinessQualityV1.Absent;
import com.eda.product.BusinessQualityV1.Report;
import com.eda.product.RunLineageV1;
import java.util.*;

public final class BusinessQualitySmoke {
    static int checks;
    static void check(boolean ok,String why){checks++;if(!ok)throw new AssertionError(why);}
    static void fails(Runnable r,String why){checks++;try{r.run();throw new AssertionError("accepted "+why);}catch(IllegalArgumentException expected){}}
    static CanonicalTypedValue v(Type t,Object o){return new CanonicalTypedValue(t,o);}
    static ProjectionPayload payload(Map<String,CanonicalTypedValue> m){return ProjectionPayload.encode(m);}
    static BusinessQualityV1.Rule r(String id,Stage stage,Shape shape,String field,Kind kind,Severity severity,Absent missing,Absent nil,String min,String max){
        return new BusinessQualityV1.Rule(id,stage,shape,field,kind,severity,missing,nil,min,max);
    }
    static final TargetTransport NO_TARGET=new TargetTransport(){
        AssertionError mutation(){return new AssertionError("pure quality/plan touched target");}
        public Optional<TerminalEvidence> terminal(Claim c){throw mutation();}
        public void claim(Claim c){throw mutation();}
        public String apply(Claim c,Batch b){throw mutation();}
        public TerminalEvidence finish(Claim c){throw mutation();}
        public TerminalEvidence abort(Claim c){throw mutation();}
    };
    static FrozenRun plan(FullReferenceObservation obs,LowCodeMappingV1 mapping,String batch,Checkpoint cp){
        var source=new SourceRegistration(obs.sourceId(),obs.registrationVersion(),AccessMode.BATCH,Set.of(obs.scopeKey()),scope->obs);
        var binding=new com.eda.platform.PlatformPlanningV2.Binding(source,obs.scopeKey(),
            new TargetRegistration("office-target","b".repeat(64),"stock-physical","p1",NO_TARGET),new MapperRegistration(mapping.digest(),mapping));
        var selection=binding.selection();
        return new Catalog(List.of(binding)).plan(new Principal("operator",Set.of(new Grant(selection,Permission.PLAN))),selection,
            cp==null?Checkpoint.initial(binding.route()):cp,batch);
    }
    static BusinessQualityV1.RuleResult ruleResult(Report report,String id){return report.results().stream().filter(x->x.ruleId().equals(id)).findFirst().orElseThrow();}
    public static void main(String[] args){
        Key k1=Key.resource("office","Item","pen"),k2=Key.resource("office","Item","paper"),k3=Key.resource("office","Item","eraser");
        Shape shape=Shape.of(k1);
        Model sourceModel=new Model("quality-source",List.of(new EntitySpec(shape,List.of(
            new FieldSpec("sku",Type.STRING,true,false),new FieldSpec("name",Type.STRING,false,true),
            new FieldSpec("quantity",Type.STRING,true,false)))));
        Model targetModel=new Model("quality-target",List.of(new EntitySpec(shape,List.of(
            new FieldSpec("sku",Type.STRING,true,false),new FieldSpec("label",Type.STRING,false,true),
            new FieldSpec("quantity",Type.INTEGER,true,false)))));
        LowCodeMappingV1 mapping=new LowCodeMappingV1(sourceModel,targetModel,List.of(new EntityMapping(shape,List.of(
            Rule.from("sku","sku",Op.COPY,AbsentPolicy.ERROR,AbsentPolicy.ERROR,null),
            Rule.from("label","name",Op.TRIM_ASCII,AbsentPolicy.OMIT,AbsentPolicy.NULL,null),
            Rule.from("quantity","quantity",Op.STRING_TO_INTEGER,AbsentPolicy.ERROR,AbsentPolicy.ERROR,null)))));
        Projection projection=new Projection(List.of(
            new Entry(k1,payload(Map.of("sku",v(Type.STRING,"dup-1"),"name",v(Type.STRING,"\u00a0\u3000\u000b"), "quantity",v(Type.STRING,"2")))),
            new Entry(k2,payload(Map.of("sku",v(Type.STRING,"dup-1"),"quantity",v(Type.STRING,"101")))),
            new Entry(k3,payload(Map.of("sku",v(Type.STRING,"dup-1"),"name",v(Type.NULL,null),"quantity",v(Type.STRING,"0"))))));
        FullReferenceObservation obs=new FullReferenceObservation("office-source","office","a".repeat(64),1,"r1",projection);
        FrozenRun run=plan(obs,mapping,"run1",null);
        var rules=List.of(
            r("qty-range",Stage.TARGET,shape,"quantity",Kind.NUMERIC_RANGE,Severity.HARD,Absent.FAIL,Absent.FAIL,"0","100.00"),
            r("unique-sku",Stage.SOURCE,shape,"sku",Kind.UNIQUE,Severity.HARD,Absent.FAIL,Absent.FAIL,null,null),
            r("name-present",Stage.SOURCE,shape,"name",Kind.PRESENT,Severity.WARN,Absent.FAIL,Absent.SKIP,null,null),
            r("label-nonblank",Stage.TARGET,shape,"label",Kind.NON_BLANK,Severity.WARN,Absent.SKIP,Absent.FAIL,null,null),
            r("count-minmax",Stage.TARGET,shape,null,Kind.ROW_COUNT,Severity.HARD,Absent.FAIL,Absent.FAIL,"1","5"));
        var policy=new BusinessQualityV1.Policy(sourceModel,targetModel,rules);
        var report=BusinessQualityV1.evaluate(policy.digest(),policy,mapping,obs,run);
        check(report.hardViolations()==4&&!report.passesHardGate(),"range + all duplicate members hard");
        check(report.warningViolations()==3,"warn missing+blank+null");
        fails(report::requireHardGate,"hard gate rejects");
        check(ruleResult(report,"unique-sku").violations()==3,"all duplicate participants counted once");
        check(ruleResult(report,"unique-sku").sampleDigests().stream().distinct().count()==3,"duplicate samples include all distinct rows");
        check(ruleResult(report,"unique-sku").sampleDigests().stream().allMatch(x->x.matches("[0-9a-f]{64}")&&!x.equals(k1.identity())),"opaque digests not raw row IDs");
        var present=ruleResult(report,"name-present");
        check(present.missing()==1&&present.explicitNull()==1&&present.skipped()==1&&present.violations()==1,"missing and NULL separately counted");
        var blank=ruleResult(report,"label-nonblank");
        check(blank.matched()==3&&blank.missing()==1&&blank.explicitNull()==1&&blank.skipped()==1&&blank.violations()==2,"blank and null explicit policy");
        check(ruleResult(report,"count-minmax").matched()==3&&ruleResult(report,"count-minmax").violations()==0,"row count");
        var reversed=new ArrayList<>(rules);Collections.reverse(reversed);
        check(new BusinessQualityV1.Policy(sourceModel,targetModel,reversed).digest().equals(policy.digest()),"rule ordering stable");
        check(BusinessQualityV1.evaluate(policy.digest(),policy,mapping,obs,run).digest().equals(report.digest()),"quality report deterministic");
        check(report.binding().manifestDigest().equals(run.manifest().digest())&&report.binding().mappingDigest().equals(mapping.digest())
            &&report.binding().sourceProjectionDigest().equals(projection.digest()),"exact manifest/mapping/source binding");
        check(report.binding().nextTargetProjectionDigest().equals(run.next().digest()),"exact target projection binding");
        var passPolicy=new BusinessQualityV1.Policy(sourceModel,targetModel,List.of(
            r("warn-only",Stage.SOURCE,shape,"name",Kind.NON_NULL,Severity.WARN,Absent.FAIL,Absent.FAIL,null,null)));
        var pass=BusinessQualityV1.evaluate(passPolicy.digest(),passPolicy,mapping,obs,run);pass.requireHardGate();
        check(pass.passesHardGate()&&pass.warningViolations()==2,"warnings do not block");
        check(!pass.digest().equals(report.digest()),"policy bound to report");
        fails(()->BusinessQualityV1.evaluate(policy.digest(),passPolicy,mapping,obs,run),"reject unapproved substitute policy");
        fails(()->RunLineageV1.assemble(run,policy.digest(),pass,null,null),"reject report for unapproved substitute policy");
        var originalBlank=run.next().entries().get(k1.identity()).payload().fields().get("label").value();
        check(originalBlank.equals("\u00a0\u3000\u000b"),"Unicode whitespace survived ASCII-only mapping for quality test");

        var pending=RunLineageV1.assemble(run,policy.digest(),report,null,null);
        check(pending.receiptState()==RunLineageV1.ReceiptState.NO_RECEIPT&&pending.receiptId()==null&&!pending.hardGateConflict(),"no receipt");
        check(pending.pinCandidates().stream().anyMatch(x->x.kind()==RunLineageV1.PinKind.MAPPING&&x.digest().equals(mapping.digest())),"mapping pin candidate");
        check(pending.pinCandidates().stream().anyMatch(x->x.kind()==RunLineageV1.PinKind.QUALITY_POLICY&&x.digest().equals(policy.digest())),"quality pin candidate");
        var finished=TerminalEvidence.of(run.claim(1),TerminalKind.FINISHED);
        var evidence=RunLineageV1.assemble(run,policy.digest(),report,2L,finished);
        check(evidence.receiptState()==RunLineageV1.ReceiptState.CHECKSUM_BOUND_FINISHED&&evidence.hardGateConflict(),"finished hard quality conflict remains visible");
        check(evidence.receiptEpoch()==1&&evidence.observedClaimEpoch()==2&&evidence.committedSuccessSequence()==1,"older exact terminal and claim epoch");
        check(evidence.pinCandidates().stream().anyMatch(x->x.kind()==RunLineageV1.PinKind.TERMINAL_RECEIPT&&x.digest().equals(finished.receiptId())),"terminal candidate");
        check(!evidence.digest().equals(pending.digest()),"receipt changes evidence digest");
        check(RunLineageV1.assemble(run,policy.digest(),report,2L,finished).digest().equals(evidence.digest()),"deterministic lineage");
        fails(()->RunLineageV1.assemble(run,policy.digest(),report,null,finished),"receipt needs trusted epoch");
        fails(()->RunLineageV1.assemble(run,policy.digest(),report,0L,finished),"invalid epoch");
        TerminalEvidence future=TerminalEvidence.of(run.claim(2),TerminalKind.FINISHED);
        fails(()->RunLineageV1.assemble(run,policy.digest(),report,1L,future),"future receipt epoch mismatch");
        TerminalEvidence forged=new TerminalEvidence(finished.laneId(),finished.planDigest(),finished.sequence(),finished.batchId(),
            finished.receiverEpoch(),finished.manifestDigest(),finished.kind(),finished.committedSuccessSequence(),
            finished.committedProjectionDigest(),"f".repeat(64));
        fails(()->RunLineageV1.assemble(run,policy.digest(),report,2L,forged),"invalid receipt checksum");
        var aborted=RunLineageV1.assemble(run,policy.digest(),report,1L,TerminalEvidence.of(run.claim(1),TerminalKind.ABORTED));
        check(aborted.receiptState()==RunLineageV1.ReceiptState.CHECKSUM_BOUND_ABORTED&&!aborted.hardGateConflict()
            &&aborted.committedSuccessSequence()==0&&aborted.committedProjectionDigest()==null,"abort baseline not advanced");
        var other=plan(obs,mapping,"other-run",null);
        fails(()->RunLineageV1.assemble(other,policy.digest(),report,1L,null),"report cannot be replayed against another manifest");
        fails(()->RunLineageV1.assemble(run,policy.digest(),report,1L,TerminalEvidence.of(other.claim(1),TerminalKind.FINISHED)),"other manifest receipt");
        var sameDataDifferentRev=new FullReferenceObservation("office-source","office","a".repeat(64),2,"r2",projection);
        fails(()->BusinessQualityV1.evaluate(policy.digest(),policy,mapping,sameDataDifferentRev,run),"same payload different revision");
        var sameDataDifferentReg=new FullReferenceObservation("office-source","office","c".repeat(64),1,"r1",projection);
        fails(()->BusinessQualityV1.evaluate(policy.digest(),policy,mapping,sameDataDifferentReg,run),"same payload different registration");
        Model wrongModel=new Model("wrong-target",new ArrayList<>(targetModel.entities().values()));
        var wrongPolicy=new BusinessQualityV1.Policy(sourceModel,wrongModel,List.of());
        fails(()->BusinessQualityV1.evaluate(wrongPolicy.digest(),wrongPolicy,mapping,obs,run),"wrong model version even with matching policy digest");
        fails(()->new BusinessQualityV1.Policy(sourceModel,targetModel,List.of(rules.get(0),rules.get(0))),"duplicate rules");
        fails(()->new BusinessQualityV1.Policy(sourceModel,targetModel,List.of(r("unknown",Stage.SOURCE,shape,"no-field",Kind.PRESENT,Severity.HARD,Absent.FAIL,Absent.SKIP,null,null))),"unknown field");
        fails(()->new BusinessQualityV1.Policy(sourceModel,targetModel,List.of(r("wrong-type",Stage.SOURCE,shape,"name",Kind.NUMERIC_RANGE,Severity.HARD,Absent.FAIL,Absent.FAIL,"0","1"))),"range type mismatch");
        fails(()->r("reverse",Stage.TARGET,shape,"quantity",Kind.NUMERIC_RANGE,Severity.HARD,Absent.FAIL,Absent.FAIL,"10","1"),"reverse range");
        // Empty projection has zero matched field checks; explicit shape-level count gate detects empty.
        var empty=new FullReferenceObservation("office-source","office","a".repeat(64),2,"r2",Projection.empty());
        var emptyRun=plan(empty,mapping,"empty",null);
        var emptyReport=BusinessQualityV1.evaluate(policy.digest(),policy,mapping,empty,emptyRun);
        check(ruleResult(emptyReport,"count-minmax").violations()==1&&ruleResult(emptyReport,"count-minmax").matched()==0
            &&!emptyReport.passesHardGate(),"empty shape row-count gate");
        check(ruleResult(emptyReport,"unique-sku").matched()==0,"empty field rules not proof of completeness");
        var many=new ArrayList<Entry>();
        for(int i=0;i<20;i++)many.add(new Entry(Key.resource("office","Item","row"+i),payload(Map.of(
            "sku",v(Type.STRING,"same"),"name",v(Type.STRING,"ok"),"quantity",v(Type.STRING,"1")))));
        var manyObs=new FullReferenceObservation("office-source","office","a".repeat(64),3,"r3",new Projection(many));
        var manyReport=BusinessQualityV1.evaluate(policy.digest(),policy,mapping,manyObs,plan(manyObs,mapping,"many",null));
        check(ruleResult(manyReport,"unique-sku").violations()==20&&ruleResult(manyReport,"unique-sku").sampleDigests().size()==BusinessQualityV1.MAX_SAMPLES_PER_RULE,"bounded sample but exact violation count");
        var prior=new Checkpoint(run.manifest().plan().route(),1,1,1,obs.revision(),obs.registrationVersion(),
            obs.sourceProjection().digest(),mapping.digest(),run.next());
        var next=plan(sameDataDifferentRev,mapping,"next",prior);
        Report nextReport=BusinessQualityV1.evaluate(policy.digest(),policy,mapping,sameDataDifferentRev,next);
        var nextEvidence=RunLineageV1.assemble(next,policy.digest(),nextReport,null,null);
        check(nextEvidence.binding().priorTargetProjectionDigest().equals(run.next().digest()),"previous successful target projection included");
        check(nextEvidence.pinCandidates().stream().anyMatch(x->x.kind()==RunLineageV1.PinKind.SOURCE_PROJECTION&&x.digest().equals(obs.sourceProjection().digest())),"prior source projection candidate");
        System.out.println("BusinessQualitySmoke checks="+checks+" quality + exact lineage + checksum-only receipt");
    }
}
