package com.eda.product;

import com.eda.delivery.protocol.PlatformWireV2.Key;
import com.eda.delivery.protocol.PlatformWireV2.Subject;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.Entry;
import com.eda.platform.PlatformPlanningV2.FullReferenceObservation;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * P10-A bounded, pure association evaluator for ordinary business records.
 * No IO, source connector, DB, auth, scheduling or target mutations here.
 * Trusted orchestration must authenticate, verify real coverage/coherent epoch,
 * and persist the exact model/vector/result using CAS; a digest is not authority.
 * Asynchronous observations never produce an applicable target transition.
 */
public final class BusinessAssociation {
    public static final int MAX_SOURCES=8,MAX_RULES=32,MAX_FIELDS=8,MAX_ASSOCIATIONS=10000;
    public static final long MAX_SOURCE_BYTES=64L*1024*1024,MAX_SOURCE_ROWS=40000,MAX_SCAN_ROWS=200000;
    private static final Duration MAX_WINDOW=Duration.ofDays(7);
    private BusinessAssociation(){}
    private static void require(boolean ok,String reason){if(!ok)throw new IllegalArgumentException(reason);}
    private static String id(String value,int max){
        require(value!=null&&!value.isBlank()&&value.equals(value.strip())
                &&value.getBytes(StandardCharsets.UTF_8).length<=max
                &&value.codePoints().noneMatch(c->Character.isISOControl(c)||c>=0xD800&&c<=0xDFFF),
                "invalid identifier");
        return value;
    }
    private static String hash(String value){ReceiverProtocol.requireDigest(value);return value;}
    private static String digest(String domain,String... args){
        var d=new ReceiverProtocol.Digester(domain);for(String a:args)d.add(a);return d.finish();
    }
    private static Duration window(Duration duration){
        require(duration!=null&&!duration.isNegative()&&!duration.isZero()&&duration.compareTo(MAX_WINDOW)<=0,"invalid bounded time window");
        return duration;
    }
    private static boolean matchType(Type t){
        return t==Type.STRING||t==Type.BOOLEAN||t==Type.INTEGER||t==Type.DECIMAL;
    }
    /** One logical source and one exact authorized scope; registration version content-addressed. */
    public record SourceSpec(String sourceId,String scope,String registrationVersion) {
        public SourceSpec{id(sourceId,128);id(scope,512);hash(registrationVersion);}
        public String identity(){return digest("eda-association-source-v1",sourceId,scope);}
    }
    /** Entity type/container selection and ordered, strictly typed composite matching fields. */
    public record Field(String name,Type type){
        public Field{id(name,128);require(matchType(type),"unsupported association match type");}
    }
    public record Entity(SourceSpec source,String container,String resourceType,List<Field> fields){
        public Entity{
            Objects.requireNonNull(source);id(container,256);id(resourceType,128);
            require(fields!=null&&!fields.isEmpty()&&fields.size()<=MAX_FIELDS,"association key field cap");
            fields=List.copyOf(fields);
            require(fields.stream().map(Field::name).distinct().count()==fields.size(),"duplicate match field");
        }
        public String digest(){
            var d=new ReceiverProtocol.Digester("eda-association-entity-v1");
            d.add(source.identity());d.add(source.registrationVersion());d.add(container);d.add(resourceType);
            d.add(Integer.toString(fields.size()));
            for(Field f:fields){d.add(f.name());d.add(f.type().name());}return d.finish();
        }
    }
    public enum Cardinality { ONE_TO_ONE,ONE_TO_MANY,MANY_TO_ONE }
    /** NULL and missing values never match; optionality is explicit, not inferred. */
    public enum MissingPolicy { QUARANTINE,ALLOW_UNMATCHED }
    public enum UnmatchedPolicy { QUARANTINE,ALLOW_UNMATCHED }
    public record Rule(String ruleId,Entity left,Entity right,Cardinality cardinality,
                       MissingPolicy missing,UnmatchedPolicy unmatched){
        public Rule{
            id(ruleId,128);Objects.requireNonNull(left);Objects.requireNonNull(right);
            Objects.requireNonNull(cardinality);Objects.requireNonNull(missing);Objects.requireNonNull(unmatched);
            require(!left.source().identity().equals(right.source().identity()),"P10-A requires distinct source scopes");
            require(left.fields().size()==right.fields().size(),"composite match arity mismatch");
            for(int i=0;i<left.fields().size();i++)
                require(left.fields().get(i).type()==right.fields().get(i).type(),"composite type mismatch");
        }
        public String version(){return digest("eda-association-rule-v1",ruleId,left.digest(),right.digest(),cardinality.name(),missing.name(),unmatched.name());}
    }
    /** Every required source derives from a declared rule; no unreferenced mutable external input. */
    public static final class Model {
        private final String modelId,version;
        private final SortedMap<String,SourceSpec> required;
        private final SortedMap<String,Rule> rules;
        private final Duration maxAge,maxSkew;
        public Model(String modelId,List<Rule> rules,Duration maxAge,Duration maxSkew){
            this.modelId=id(modelId,128);this.maxAge=window(maxAge);this.maxSkew=window(maxSkew);
            require(rules!=null&&!rules.isEmpty()&&rules.size()<=MAX_RULES,"association rule cap");
            var rs=new TreeMap<String,Rule>();var sources=new TreeMap<String,SourceSpec>();
            for(Rule r:List.copyOf(rules)){
                require(rs.putIfAbsent(r.ruleId(),r)==null,"duplicate association rule");
                for(SourceSpec spec:List.of(r.left().source(),r.right().source())){
                    SourceSpec before=sources.putIfAbsent(spec.identity(),spec);
                    require(before==null||before.equals(spec),"conflicting source registration in model");
                }
            }
            require(sources.size()>=2&&sources.size()<=MAX_SOURCES,"required source vector cap");
            this.required=Collections.unmodifiableSortedMap(sources);
            this.rules=Collections.unmodifiableSortedMap(rs);
            var d=new ReceiverProtocol.Digester("eda-association-model-v1");d.add(modelId);d.add(maxAge.toString());d.add(maxSkew.toString());
            d.add(Integer.toString(rs.size()));for(var r:rs.values())d.add(r.version());this.version=d.finish();
        }
        public String modelId(){return modelId;}
        public String version(){return version;}
        public Map<String,SourceSpec> required(){return required;}
        public Map<String,Rule> rules(){return rules;}
        public Duration maxAge(){return maxAge;}
        public Duration maxSkew(){return maxSkew;}
    }
    /**
     * Copy only immutable reference projection; coverageDigest and epoch are evidence
     * identifiers, not proof. Never construct from an untrusted HTTP request body.
     */
    public record Observation(FullReferenceObservation data,Instant capturedAt,String coverageDigest,String epoch){
        public Observation{
            Objects.requireNonNull(data);Objects.requireNonNull(capturedAt);hash(coverageDigest);
            if(epoch!=null)id(epoch,128);
        }
        public String sourceIdentity(){return digest("eda-association-source-v1",data.sourceId(),data.scopeKey());}
        public String evidenceDigest(){
            return digest("eda-association-observation-v1",sourceIdentity(),data.registrationVersion(),Long.toString(data.ordinal()),
                    data.revision(),data.sourceProjection().digest(),capturedAt.toString(),coverageDigest,epoch);
        }
    }
    /** Immutable complete observation vector; trust still requires verifier and monotonic validation. */
    public static final class Vector {
        private final SortedMap<String,Observation> observations;
        private final String digest;
        public Vector(List<Observation> observations){
            require(observations!=null&&!observations.isEmpty()&&observations.size()<=MAX_SOURCES,"association vector cap");
            var sorted=new TreeMap<String,Observation>();long rows=0,bytes=0;
            for(Observation o:List.copyOf(observations)){
                require(sorted.putIfAbsent(o.sourceIdentity(),o)==null,"duplicate source observation");
                rows=Math.addExact(rows,o.data().sourceProjection().entries().size());
                require(rows<=MAX_SOURCE_ROWS,"association vector row budget");
                for(Entry e:o.data().sourceProjection().entries().values()){
                    bytes=Math.addExact(bytes,e.payload().size());require(bytes<=MAX_SOURCE_BYTES,"association vector byte budget");
                }
            }
            this.observations=Collections.unmodifiableSortedMap(sorted);
            var d=new ReceiverProtocol.Digester("eda-association-vector-v1");
            d.add(Integer.toString(sorted.size()));for(Observation o:sorted.values())d.add(o.evidenceDigest());this.digest=d.finish();
        }
        public Map<String,Observation> observations(){return observations;}
        public String digest(){return digest;}
    }
    /**
     * Trusted, server-owned verifier; methods must authenticate the exact evidence,
     * not merely check a client-supplied label/digest. verifySourceHistory consults
     * durable authoritative history for the whole logical source+scope+registration,
     * not just the adjacent accepted derived vector. It must bind the real producer,
     * ordinal, revision, capturedAt, coverage/epoch evidence and projection digest,
     * reject revision reuse at any earlier ordinal, stale capture relabelled as fresh,
     * and non-authoritative replay. Missing/unavailable history must fail closed.
     * The pure evaluator itself cannot establish durable history or source authority.
     */
    public interface EvidenceVerifier {
        boolean verifyCoverage(SourceSpec expected,Observation observation);
        boolean verifySourceHistory(SourceSpec expected,Observation observation);
        boolean verifyCoherentEpoch(Model model,Vector exactVector,String commonEpoch);
    }
    /** Original resource identity remains source-qualified; same names from different sources do not merge. */
    public record Endpoint(SourceSpec source,Key key){
        public Endpoint{Objects.requireNonNull(source);Objects.requireNonNull(key);require(key.subject()==Subject.RESOURCE,"resource endpoint required");}
        public String identity(){return digest("eda-association-endpoint-v1",source.identity(),key.identity());}
    }
    public record Association(String modelId,String ruleId,String ruleVersion,Endpoint left,Endpoint right){
        public Association{id(modelId,128);id(ruleId,128);hash(ruleVersion);Objects.requireNonNull(left);Objects.requireNonNull(right);}
        public String identity(){return digest("eda-association-edge-v1",modelId,ruleId,left.identity(),right.identity());}
    }
    /**
     * Applicable is a pure candidate, NOT a committed state. Only caller's exact
     * durable prior accepted target/derived-state receipt may be used as baseline.
     * Candidate includes all evidence needed to verify a later storage CAS.
     */
    public sealed interface Evaluation permits Applicable,Proposal,Quarantined {
        String modelVersion();String vectorDigest();
    }
    public static final class Applicable implements Evaluation {
        private final String modelVersion;
        private final Vector vector;
        private final String priorDigest,stateDigest;
        private final List<Association> complete,added,removed;
        private Applicable(String modelVersion,Vector vector,String priorDigest,List<Association> complete,
                           List<Association> added,List<Association> removed){
            this.modelVersion=modelVersion;this.vector=vector;this.priorDigest=priorDigest;
            this.complete=List.copyOf(complete);this.added=List.copyOf(added);this.removed=List.copyOf(removed);
            var d=new ReceiverProtocol.Digester("eda-association-applicable-v1");
            d.add(modelVersion);d.add(vector.digest());d.add(Integer.toString(complete.size()));
            for(Association a:complete){d.add(a.identity());d.add(a.ruleVersion());}this.stateDigest=d.finish();
        }
        @Override public String modelVersion(){return modelVersion;}
        @Override public String vectorDigest(){return vector.digest();}
        public Vector vector(){return vector;}
        public String priorDigest(){return priorDigest;}
        public String stateDigest(){return stateDigest;}
        public List<Association> complete(){return complete;}
        public List<Association> added(){return added;}
        public List<Association> removed(){return removed;}
    }
    /** Async mode: only proposed additions, and count of previously present but now unconfirmed edges. */
    public record Proposal(String modelVersion,String vectorDigest,List<Association> proposedAdditions,int unconfirmedAbsences)
            implements Evaluation{
        public Proposal{hash(modelVersion);hash(vectorDigest);proposedAdditions=List.copyOf(proposedAdditions);require(unconfirmedAbsences>=0,"negative absences");}
    }
    public enum Reason { WRONG_SOURCE_VECTOR, SOURCE_REGISTRATION_CHANGED, STALE_OR_FUTURE, EXCESSIVE_SKEW,
        COVERAGE_UNVERIFIED, SOURCE_HISTORY_UNVERIFIED, PRIOR_MODEL_CHANGED, SOURCE_REGRESSION, SAME_ORDINAL_DRIFT, REVISION_REUSED,
        MISSING_MATCH_KEY, TYPE_MISMATCH, UNMATCHED, CARDINALITY_CONFLICT, BUDGET_EXCEEDED }
    public record Quarantined(String modelVersion,String vectorDigest,Reason reason) implements Evaluation{
        public Quarantined{hash(modelVersion);hash(vectorDigest);Objects.requireNonNull(reason);}
    }
    private static final class Invalid extends RuntimeException {
        private final Reason reason;
        private Invalid(Reason reason){super(reason.name());this.reason=reason;}
    }
    private static void check(boolean ok,Reason reason){if(!ok)throw new Invalid(reason);}
    private static boolean sameData(Observation before,Observation after){
        return before.data().revision().equals(after.data().revision())
                &&before.data().sourceProjection().digest().equals(after.data().sourceProjection().digest())
                &&before.coverageDigest().equals(after.coverageDigest())&&Objects.equals(before.epoch(),after.epoch());
    }
    private static void validate(Model model,Vector vector,Applicable prior,Instant now,EvidenceVerifier verifier){
        check(vector.observations.keySet().equals(model.required.keySet()),Reason.WRONG_SOURCE_VECTOR);
        if(prior!=null)check(model.version.equals(prior.modelVersion),Reason.PRIOR_MODEL_CHANGED);
        Instant min=now,max=Instant.MIN;
        for(var e:vector.observations.entrySet()){
            Observation o=e.getValue();SourceSpec expected=model.required.get(e.getKey());
            check(expected.registrationVersion().equals(o.data().registrationVersion()),Reason.SOURCE_REGISTRATION_CHANGED);
            check(!o.capturedAt().isAfter(now)&&Duration.between(o.capturedAt(),now).compareTo(model.maxAge)<=0,Reason.STALE_OR_FUTURE);
            if(o.capturedAt().isBefore(min))min=o.capturedAt();if(o.capturedAt().isAfter(max))max=o.capturedAt();
            check(verifier.verifyCoverage(expected,o),Reason.COVERAGE_UNVERIFIED);
            check(verifier.verifySourceHistory(expected,o),Reason.SOURCE_HISTORY_UNVERIFIED);
            if(prior!=null){
                Observation old=prior.vector.observations.get(e.getKey());
                check(o.data().ordinal()>=old.data().ordinal()&&!o.capturedAt().isBefore(old.capturedAt()),Reason.SOURCE_REGRESSION);
                if(o.data().ordinal()==old.data().ordinal())check(sameData(old,o),Reason.SAME_ORDINAL_DRIFT);
                else check(!o.data().revision().equals(old.data().revision()),Reason.REVISION_REUSED);
            }
        }
        check(Duration.between(min,max).compareTo(model.maxSkew)<=0,Reason.EXCESSIVE_SKEW);
    }
    /** Build composite key from strictly typed canonical digests; NULL/missing cannot match. */
    private static String matchKey(Entry entry,Entity entity,Rule r){
        Map<String,CanonicalTypedValue> payload=entry.payload().fields();
        var d=new ReceiverProtocol.Digester("eda-association-match-key-v1");d.add(Integer.toString(entity.fields().size()));
        boolean absent=false;
        for(Field f:entity.fields()){
            CanonicalTypedValue v=payload.get(f.name());
            if(v==null||v.type()==Type.NULL||v.type()==Type.MISSING){absent=true;continue;}
            check(v.type()==f.type(),Reason.TYPE_MISMATCH);
            d.add(v.type().name());d.add(v.digest());
        }
        if(absent){
            check(r.missing()==MissingPolicy.ALLOW_UNMATCHED,Reason.MISSING_MATCH_KEY);
            return null;
        }
        return d.finish();
    }
    private static class Budget {
        long scanned;
        void scan(){check(++scanned<=MAX_SCAN_ROWS,Reason.BUDGET_EXCEEDED);}
    }
    private static SortedMap<String,List<Endpoint>> index(Entity entity,Rule r,Vector vector,Budget budget){
        var index=new TreeMap<String,List<Endpoint>>();
        Observation o=vector.observations.get(entity.source().identity());
        for(Entry e:o.data().sourceProjection().entries().values()){
            budget.scan();
            Key k=e.key();
            if(k.subject()!=Subject.RESOURCE||!k.container().equals(entity.container())||!k.resourceType().equals(entity.resourceType()))continue;
            String match=matchKey(e,entity,r);
            if(match==null)continue;
            index.computeIfAbsent(match,ignored->new ArrayList<>()).add(new Endpoint(entity.source(),k));
        }
        return index;
    }
    private static SortedMap<String,Association> candidate(Model model,Vector vector){
        var out=new TreeMap<String,Association>();var budget=new Budget();
        for(Rule r:model.rules.values()){
            var left=index(r.left(),r,vector,budget);var right=index(r.right(),r,vector,budget);
            if(r.unmatched()==UnmatchedPolicy.QUARANTINE)
                check(left.keySet().equals(right.keySet()),Reason.UNMATCHED);
            for(var l:left.entrySet()){
                List<Endpoint> rr=right.get(l.getKey());if(rr==null)continue;
                List<Endpoint> ll=l.getValue();
                check(switch(r.cardinality()){
                    case ONE_TO_ONE -> ll.size()==1&&rr.size()==1;
                    case ONE_TO_MANY -> ll.size()==1;
                    case MANY_TO_ONE -> rr.size()==1;
                },Reason.CARDINALITY_CONFLICT);
                check((long)out.size()+(long)ll.size()*rr.size()<=MAX_ASSOCIATIONS,Reason.BUDGET_EXCEEDED);
                for(Endpoint a:ll)for(Endpoint b:rr){
                    Association edge=new Association(model.modelId(),r.ruleId(),r.version(),a,b);
                    check(out.putIfAbsent(edge.identity(),edge)==null,Reason.CARDINALITY_CONFLICT);
                }
            }
        }
        return out;
    }
    /**
     * No output on invalid vectors/ambiguous data. Async/proposal mode never
     * yields an applicable transition or exposes a removed-edge list.
     */
    public static Evaluation evaluate(Model model,Vector vector,Applicable prior,Instant trustedNow,EvidenceVerifier verifier){
        Objects.requireNonNull(model);Objects.requireNonNull(vector);Objects.requireNonNull(trustedNow);Objects.requireNonNull(verifier);
        try{
            validate(model,vector,prior,trustedNow,verifier);
            var edges=candidate(model,vector);
            var previous=new TreeMap<String,Association>();
            if(prior!=null)for(Association a:prior.complete)previous.put(a.identity(),a);
            var additions=new ArrayList<Association>();
            for(var e:edges.entrySet())if(!previous.containsKey(e.getKey()))additions.add(e.getValue());
            int absences=0;for(String key:previous.keySet())if(!edges.containsKey(key))absences++;
            String epoch=vector.observations.values().iterator().next().epoch();
            boolean coherent=epoch!=null&&vector.observations.values().stream().allMatch(o->epoch.equals(o.epoch()))
                    &&verifier.verifyCoherentEpoch(model,vector,epoch);
            if(!coherent)return new Proposal(model.version(),vector.digest(),additions,absences);
            var removals=new ArrayList<Association>();
            for(var e:previous.entrySet())if(!edges.containsKey(e.getKey()))removals.add(e.getValue());
            return new Applicable(model.version(),vector,prior==null?null:prior.stateDigest,
                    new ArrayList<>(edges.values()),additions,removals);
        }catch(Invalid invalid){
            return new Quarantined(model.version(),vector.digest(),invalid.reason);
        }
    }
}
