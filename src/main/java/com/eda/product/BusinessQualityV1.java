package com.eda.product;

import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.product.BusinessMetadataV1.*;
import java.math.BigDecimal;
import java.util.*;

/** P13-A pure, bounded quality evaluation of an exact in-memory generic business plan. */
public final class BusinessQualityV1 {
    private BusinessQualityV1(){}
    public static final int MAX_RULES=128,MAX_RULES_PER_SHAPE=16,MAX_SAMPLES_PER_RULE=8,
        MAX_UNIQUE_VALUES=100000;
    public enum Stage { SOURCE, TARGET }
    public enum Severity { HARD, WARN }
    public enum Kind { PRESENT, NON_NULL, NON_BLANK, NUMERIC_RANGE, UNIQUE, ROW_COUNT }
    public enum Absent { FAIL, SKIP }
    private static void require(boolean ok,String reason){if(!ok)throw new IllegalArgumentException(reason);}
    private static String ruleId(String s){
        require(s!=null&&s.matches("[A-Za-z0-9._-]{1,96}"),"invalid quality rule ID");return s;
    }
    private static String bound(String number){
        require(number!=null&&number.length()<=1024&&number.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?"),"invalid exact range bound");
        return new BigDecimal(number).stripTrailingZeros().toPlainString();
    }
    public record Rule(String id,Stage stage,Shape shape,String field,Kind kind,Severity severity,
                       Absent onMissing,Absent onNull,String minimum,String maximum){
        public Rule{
            ruleId(id);Objects.requireNonNull(stage);Objects.requireNonNull(shape);
            Objects.requireNonNull(kind);Objects.requireNonNull(severity);Objects.requireNonNull(onMissing);Objects.requireNonNull(onNull);
            if(kind==Kind.ROW_COUNT){
                require(field==null&&onMissing==Absent.FAIL&&onNull==Absent.FAIL,"ROW_COUNT is a shape-level rule");
            }else BusinessMetadataV1.field(field);
            if(kind==Kind.PRESENT){
                require(onMissing==Absent.FAIL&&onNull==Absent.SKIP,"PRESENT fails missing only");
            }else if(kind==Kind.NON_NULL){
                require(onMissing==Absent.FAIL&&onNull==Absent.FAIL,"NON_NULL fails missing or null");
            }
            if(kind==Kind.NUMERIC_RANGE){
                minimum=bound(minimum);maximum=bound(maximum);
                require(new BigDecimal(minimum).compareTo(new BigDecimal(maximum))<=0,"invalid numeric range");
            }else if(kind==Kind.ROW_COUNT){
                require(minimum!=null&&maximum!=null&&minimum.matches("0|[1-9][0-9]{0,4}")&&maximum.matches("0|[1-9][0-9]{0,4}"),"invalid row count bounds");
                int min=Integer.parseInt(minimum),max=Integer.parseInt(maximum);
                require(min<=max&&max<=com.eda.platform.PlatformPlanningV2.MAX_PROJECTION_KEYS,"invalid row count range");
            }else require(minimum==null&&maximum==null,"range bounds only valid for range/count");
        }
        void add(ReceiverProtocol.Digester d){
            d.add(id);d.add(stage.name());shape.add(d);d.add(field);d.add(kind.name());d.add(severity.name());
            d.add(onMissing.name());d.add(onNull.name());d.add(minimum);d.add(maximum);
        }
    }
    private record Group(Stage stage,Shape shape){}
    /** Immutable policy is pinned to exact approved models, not inferred discovery. */
    public static final class Policy {
        private final String sourceModel,targetModel,digest;
        private final List<Rule> rules;
        private final Map<Group,List<Rule>> groups;
        public Policy(Model source,Model target,List<Rule> rules){
            Objects.requireNonNull(source);Objects.requireNonNull(target);Objects.requireNonNull(rules);
            require(rules.size()<=MAX_RULES,"quality rule cap");
            sourceModel=source.digest();targetModel=target.digest();
            var ordered=new TreeMap<String,Rule>();var temp=new HashMap<Group,List<Rule>>();
            for(Rule rule:rules){
                Objects.requireNonNull(rule);require(ordered.size()<MAX_RULES,"quality rule cap");
                require(ordered.putIfAbsent(rule.id(),rule)==null,"duplicate quality rule ID");
                Model model=rule.stage()==Stage.SOURCE?source:target;
                EntitySpec entity=model.requireShape(rule.shape());
                FieldSpec field=rule.kind()==Kind.ROW_COUNT?null:entity.byName().get(rule.field());
                require(rule.kind()==Kind.ROW_COUNT||field!=null,"undeclared quality field");
                if(rule.kind()==Kind.NON_BLANK)require(field.type()==Type.STRING,"NON_BLANK requires string field");
                if(rule.kind()==Kind.NUMERIC_RANGE)require(field.type()==Type.INTEGER||field.type()==Type.DECIMAL,"numeric range requires numeric field");
                var perGroup=temp.computeIfAbsent(new Group(rule.stage(),rule.shape()),x->new ArrayList<>());
                require(perGroup.size()<MAX_RULES_PER_SHAPE,"per-shape quality rules cap");perGroup.add(rule);
            }
            this.rules=List.copyOf(ordered.values());var immutable=new HashMap<Group,List<Rule>>();
            temp.forEach((k,v)->{v.sort(Comparator.comparing(Rule::id));immutable.put(k,List.copyOf(v));});groups=Map.copyOf(immutable);
            var d=new ReceiverProtocol.Digester("eda-product-quality-policy-v1");
            d.add(sourceModel);d.add(targetModel);d.add(Integer.toString(this.rules.size()));
            for(Rule r:this.rules)r.add(d);digest=d.finish();
        }
        public List<Rule> rules(){return rules;}
        public String sourceModelDigest(){return sourceModel;}
        public String targetModelDigest(){return targetModel;}
        public String digest(){return digest;}
    }
    /** No raw field values or raw row key IDs. Samples are correlation digests, NOT anonymization. */
    public record RuleResult(String ruleId,Severity severity,int matched,int missing,int explicitNull,int skipped,
                             int violations,List<String> sampleDigests){
        public RuleResult{
            sampleDigests=List.copyOf(sampleDigests);
        }
    }
    /** Exact immutable binding proven by local deterministic recomputation, not source/target authentication. */
    public record BindingEvidence(String laneId,String sourceId,String scopeKey,String sourceRegistrationVersion,
                                  long sourceOrdinal,String sourceRevision,String sourceProjectionDigest,
                                  String targetId,String targetRegistrationVersion,String sourceModelDigest,
                                  String targetModelDigest,String mappingDigest,String policyDigest,long sequence,
                                  String planDigest,String manifestDigest,String priorTargetProjectionDigest,
                                  String nextTargetProjectionDigest,String actorDigest){
        void add(ReceiverProtocol.Digester d){
            for(String s:new String[]{laneId,sourceId,scopeKey,sourceRegistrationVersion,Long.toString(sourceOrdinal),
                sourceRevision,sourceProjectionDigest,targetId,targetRegistrationVersion,sourceModelDigest,targetModelDigest,
                mappingDigest,policyDigest,Long.toString(sequence),planDigest,manifestDigest,
                priorTargetProjectionDigest,nextTargetProjectionDigest,actorDigest})d.add(s);
        }
        public String digest(){var d=new ReceiverProtocol.Digester("eda-product-quality-binding-v1");add(d);return d.finish();}
    }
    public static final class Report {
        private final BindingEvidence binding;
        private final List<RuleResult> results;
        private final int hardViolations,warningViolations;
        private final String digest;
        private Report(BindingEvidence binding,List<RuleResult> results){
            this.binding=binding;this.results=List.copyOf(results);
            int hard=0,warn=0;
            for(RuleResult r:results){if(r.severity()==Severity.HARD)hard+=r.violations();else warn+=r.violations();}
            hardViolations=hard;warningViolations=warn;
            var d=new ReceiverProtocol.Digester("eda-product-quality-report-v1");
            binding.add(d);d.add(Integer.toString(results.size()));
            for(RuleResult r:results){
                for(String s:new String[]{r.ruleId(),r.severity().name(),Integer.toString(r.matched()),
                    Integer.toString(r.missing()),Integer.toString(r.explicitNull()),Integer.toString(r.skipped()),
                    Integer.toString(r.violations()),Integer.toString(r.sampleDigests().size())})d.add(s);
                for(String sample:r.sampleDigests())d.add(sample);
            }
            digest=d.finish();
        }
        public BindingEvidence binding(){return binding;}
        public List<RuleResult> results(){return results;}
        public int hardViolations(){return hardViolations;}
        public int warningViolations(){return warningViolations;}
        public boolean passesHardGate(){return hardViolations==0;}
        public String digest(){return digest;}
        /** Orchestrator must invoke before durable freeze or any remote target write; no side effects here. */
        public void requireHardGate(){require(passesHardGate(),"business quality hard gate failed");}
    }
    private static String actor(String principal){
        var d=new ReceiverProtocol.Digester("eda-product-audit-actor-v1");d.add(principal);return d.finish();
    }
    static void verifyRunBinding(BindingEvidence actual,FrozenRun run){
        Objects.requireNonNull(actual);Objects.requireNonNull(run);
        Manifest manifest=run.manifest();Plan plan=manifest.plan();
        require(actual.laneId().equals(plan.route().laneId())&&actual.sourceId().equals(plan.route().sourceId())
            &&actual.scopeKey().equals(plan.route().scopeKey())&&actual.targetId().equals(plan.route().targetId())
            &&actual.sourceRegistrationVersion().equals(run.sourceRegistrationVersion())
            &&actual.sourceRegistrationVersion().equals(plan.sourceRegistrationVersion())
            &&actual.targetRegistrationVersion().equals(plan.targetRegistrationVersion())
            &&actual.sourceOrdinal()==run.sourceOrdinal()&&actual.sourceRevision().equals(run.sourceRevision())
            &&plan.sourceRevision().equals(actual.sourceOrdinal()+":"+actual.sourceRevision())
            &&actual.sourceProjectionDigest().equals(run.sourceDigest())&&actual.sourceProjectionDigest().equals(plan.sourceSnapshotDigest())
            &&actual.mappingDigest().equals(plan.mappingVersion())&&actual.sequence()==manifest.sequence()
            &&actual.planDigest().equals(plan.digest())&&actual.manifestDigest().equals(manifest.digest())
            &&Objects.equals(actual.priorTargetProjectionDigest(),plan.priorProjectionDigest())
            &&actual.nextTargetProjectionDigest().equals(plan.nextProjectionDigest())
            &&actual.nextTargetProjectionDigest().equals(run.next().digest())
            &&actual.actorDigest().equals(actor(run.initiatingPrincipal())),"quality evidence not bound to exact candidate");
    }
    private static BindingEvidence bind(Policy policy,LowCodeMappingV1 mapping,FullReferenceObservation observation,FrozenRun run){
        Objects.requireNonNull(policy);Objects.requireNonNull(mapping);Objects.requireNonNull(observation);Objects.requireNonNull(run);
        Manifest manifest=run.manifest();Plan plan=manifest.plan();
        require(policy.sourceModelDigest().equals(mapping.sourceModel().digest())
            &&policy.targetModelDigest().equals(mapping.targetModel().digest()),"quality model binding mismatch");
        require(observation.sourceId().equals(plan.route().sourceId())&&observation.scopeKey().equals(plan.route().scopeKey())
            &&observation.registrationVersion().equals(run.sourceRegistrationVersion())
            &&observation.ordinal()==run.sourceOrdinal()&&observation.revision().equals(run.sourceRevision())
            &&observation.sourceProjection().digest().equals(run.sourceDigest()),"quality observation mismatch");
        require(mapping.digest().equals(plan.mappingVersion()),"quality mapper mismatch");
        Projection recomputed=mapping.transform(observation.sourceProjection());
        require(recomputed.digest().equals(run.next().digest()),"quality candidate differs from mapping recomputation");
        BindingEvidence evidence=new BindingEvidence(plan.route().laneId(),observation.sourceId(),observation.scopeKey(),
            observation.registrationVersion(),observation.ordinal(),observation.revision(),observation.sourceProjection().digest(),
            plan.route().targetId(),plan.targetRegistrationVersion(),policy.sourceModelDigest(),policy.targetModelDigest(),
            mapping.digest(),policy.digest(),manifest.sequence(),plan.digest(),manifest.digest(),
            plan.priorProjectionDigest(),run.next().digest(),actor(run.initiatingPrincipal()));
        verifyRunBinding(evidence,run);
        return evidence;
    }
    private static class First {final String row;boolean counted;First(String row){this.row=row;}}
    private static class Acc {
        final Rule rule;final String binding;
        int matched,missing,explicitNull,skipped,violations;
        final List<String> samples=new ArrayList<>();
        final Map<String,First> unique=new HashMap<>();
        final BigDecimal minimum,maximum;
        Acc(Rule rule,String binding){
            this.rule=rule;this.binding=binding;
            minimum=rule.minimum()==null?null:new BigDecimal(rule.minimum());
            maximum=rule.maximum()==null?null:new BigDecimal(rule.maximum());
        }
        private String sample(String row){
            var d=new ReceiverProtocol.Digester("eda-product-quality-sample-v1");d.add(binding);d.add(rule.id());d.add(row);return d.finish();
        }
        private void violation(String row){violations++;if(samples.size()<MAX_SAMPLES_PER_RULE)samples.add(sample(row));}
        private void absent(Absent p,String row){if(p==Absent.FAIL)violation(row);else skipped++;}
        /** Fixed Unicode White_Space code points (including VT, NBSP and ideographic space). */
        private static boolean whitespace(String text){
            return text.codePoints().allMatch(c->(c>=0x09&&c<=0x0d)||c==0x20||c==0x85||c==0xa0||c==0x1680
                ||(c>=0x2000&&c<=0x200a)||c==0x2028||c==0x2029||c==0x202f||c==0x205f||c==0x3000);
        }
        void accept(CanonicalTypedValue value,String row,int[] uniquenessCount){
            matched++;
            if(rule.kind()==Kind.ROW_COUNT)return;
            if(value==null||value.type()==Type.MISSING){missing++;absent(rule.onMissing(),row);return;}
            if(value.type()==Type.NULL){explicitNull++;absent(rule.onNull(),row);return;}
            switch(rule.kind()){
                case PRESENT,NON_NULL,ROW_COUNT->{}
                case NON_BLANK->{if(whitespace(value.value().toString()))violation(row);}
                case NUMERIC_RANGE->{
                    BigDecimal v=new BigDecimal(value.value().toString());
                    if(v.compareTo(minimum)<0||v.compareTo(maximum)>0)violation(row);
                }
                case UNIQUE->{
                    // Canonical digest binds scalar type, distinct NULL/MISSING handled above.
                    First first=unique.get(value.digest());
                    if(first==null){
                        require(++uniquenessCount[0]<=MAX_UNIQUE_VALUES,"quality uniqueness state cap");
                        unique.put(value.digest(),new First(row));
                    }else{
                        if(!first.counted){violation(first.row);first.counted=true;}
                        violation(row);
                    }
                }
            }
        }
        RuleResult result(){
            int countViolation=rule.kind()==Kind.ROW_COUNT&&
                (minimum.compareTo(BigDecimal.valueOf(matched))>0||maximum.compareTo(BigDecimal.valueOf(matched))<0)?1:0;
            return new RuleResult(rule.id(),rule.severity(),matched,missing,explicitNull,skipped,violations+countViolation,samples);
        }
    }
    private static void scan(Stage stage,Projection projection,Policy policy,Map<String,Acc> accumulators,int[] uniquenessCount){
        for(Entry e:projection.entries().values()){
            var relevant=policy.groups.get(new Group(stage,Shape.of(e.key())));
            if(relevant==null)continue;
            var fields=e.payload().fields();
            for(Rule r:relevant)accumulators.get(r.id()).accept(r.kind()==Kind.ROW_COUNT?null:fields.get(r.field()),e.key().identity(),uniquenessCount);
        }
    }
    /**
     * Scan all entries on both exact stages; no sample-only pass and no mutation/filter.
     * Caller must authorize the policy/models, pinned observation, route and fields first.
     */
    public static Report evaluate(String trustedExpectedPolicyDigest,Policy policy,LowCodeMappingV1 mapping,
                                  FullReferenceObservation observation,FrozenRun run){
        ReceiverProtocol.requireDigest(trustedExpectedPolicyDigest);
        require(Objects.requireNonNull(policy).digest().equals(trustedExpectedPolicyDigest),"quality policy is not the expected approved version");
        BindingEvidence binding=bind(policy,mapping,observation,run);
        Map<String,Acc> accumulators=new TreeMap<>();
        String digest=binding.digest();
        for(Rule r:policy.rules())accumulators.put(r.id(),new Acc(r,digest));
        int[] uniquenessCount={0};
        scan(Stage.SOURCE,observation.sourceProjection(),policy,accumulators,uniquenessCount);
        scan(Stage.TARGET,run.next(),policy,accumulators,uniquenessCount);
        return new Report(binding,accumulators.values().stream().map(Acc::result).toList());
    }
}
