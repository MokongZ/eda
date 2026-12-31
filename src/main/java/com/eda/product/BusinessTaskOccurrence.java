package com.eda.product;

import com.eda.delivery.protocol.PlatformWireV2.Route;
import com.eda.delivery.protocol.ReceiverProtocol;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * P11-A pure task definition/trigger identity. No scheduler, request reservation,
 * network, durable state, native DELTA, source materialization, or target writes.
 * A stable occurrence identity and version-pinned candidate are different concepts.
 * Durable orchestration must look up the occurrence BEFORE revalidating freshness
 * against a new definition and preserve exact historical claim through restart.
 */
public final class BusinessTaskOccurrence {
    private BusinessTaskOccurrence(){}
    private static final long MIN_INTERVAL=60,MAX_INTERVAL=30L*24*3600,MAX_SECOND=253402300799L;
    private static final Duration MAX_AGE=Duration.ofDays(30);
    private static void require(boolean ok,String reason){if(!ok)throw new IllegalArgumentException(reason);}
    private static String text(String s,int max){
        require(s!=null&&!s.isBlank()&&s.equals(s.strip())&&s.getBytes(StandardCharsets.UTF_8).length<=max
            &&s.codePoints().noneMatch(c->Character.isISOControl(c)||c>=0xD800&&c<=0xDFFF),"invalid bounded identifier");
        return s;
    }
    private static String hash(String s){ReceiverProtocol.requireDigest(s);return s;}
    private static String digest(String domain,String... args){
        var d=new ReceiverProtocol.Digester(domain);for(String s:args)d.add(s);return d.finish();
    }
    private static Instant instant(Instant value,boolean exactSecond){
        require(value!=null&&value.getEpochSecond()>=0&&value.getEpochSecond()<=MAX_SECOND
                &&(!exactSecond||value.getNano()==0),"invalid UTC instant");
        return value;
    }
    private static Duration age(Duration duration){
        require(duration!=null&&!duration.isNegative()&&!duration.isZero()&&duration.compareTo(MAX_AGE)<=0,"invalid bounded age");
        return duration;
    }
    private static void fresh(Instant occurred,Instant trustedNow,Duration maxAge){
        instant(trustedNow,false);
        require(!occurred.isAfter(trustedNow)&&Duration.between(occurred,trustedNow).compareTo(maxAge)<=0,
                "new occurrence too old or from future");
    }
    public enum Trigger { MANUAL,SCHEDULE,PUSH }
    /** P11-A supports reference full snapshots only. Native DELTA authority is not implemented. */
    public enum Extraction { FULL_REFERENCE }

    /** UTC elapsed-time schedule, NOT local clock/cron/calendar schedule. */
    public record Schedule(Instant anchor,long intervalSeconds,Duration maxLateness){
        public Schedule{
            instant(anchor,true);require(intervalSeconds>=MIN_INTERVAL&&intervalSeconds<=MAX_INTERVAL,"invalid bounded UTC interval");
            age(maxLateness);
        }
        public boolean boundary(Instant occurrence){
            instant(occurrence,true);
            long elapsed=occurrence.getEpochSecond()-anchor.getEpochSecond();
            return elapsed>=0&&elapsed%intervalSeconds==0;
        }
        public String digest(){return BusinessTaskOccurrence.digest("eda-task-utc-schedule-v1",anchor.toString(),Long.toString(intervalSeconds),maxLateness.toString());}
    }
    /** Stable producer namespace is independent of credential rotation, while version pins authenticated configuration. */
    public record ProducerRegistration(String producerId,String registrationVersion,String sourceId,String scope,Duration maxAge){
        public ProducerRegistration{text(producerId,128);hash(registrationVersion);text(sourceId,128);text(scope,512);age(maxAge);}
        public String namespaceDigest(){return BusinessTaskOccurrence.digest("eda-task-producer-namespace-v1",producerId,sourceId,scope);}
        public String digest(){return BusinessTaskOccurrence.digest("eda-task-producer-registration-v1",namespaceDigest(),registrationVersion,maxAge.toString());}
    }
    /**
     * Immutable task version. Values come from trusted published registry/model,
     * not an unauthenticated public request. P8–10 digests must represent actual
     * published definitions before a task is usable in orchestration.
     */
    public static final class Definition {
        private final String taskId;
        private final Route route;
        private final String sourceVersion,targetVersion,modelVersion,mappingVersion,associationVersion;
        private final String serviceActor,familyDigest,version;
        private final Set<Trigger> triggers;
        private final Schedule schedule;
        private final ProducerRegistration producer;
        public Definition(String taskId,Route route,String sourceVersion,String targetVersion,String modelVersion,
                          String mappingVersion,String associationVersion,Set<Trigger> triggers,
                          Schedule schedule,ProducerRegistration producer,String serviceActor){
            this.taskId=text(taskId,128);this.route=Objects.requireNonNull(route);
            require(!route.targetId().equals("offline-fixture-v1"),"legacy fixture target not eligible");
            this.sourceVersion=hash(sourceVersion);this.targetVersion=hash(targetVersion);
            this.modelVersion=hash(modelVersion);this.mappingVersion=hash(mappingVersion);
            this.associationVersion=associationVersion==null?null:hash(associationVersion);
            require(triggers!=null&&!triggers.isEmpty()&&triggers.size()<=Trigger.values().length,"trigger set required");
            this.triggers=Set.copyOf(triggers);this.schedule=schedule;this.producer=producer;
            require((schedule!=null)==this.triggers.contains(Trigger.SCHEDULE),"schedule presence mismatch");
            require((producer!=null)==this.triggers.contains(Trigger.PUSH),"producer presence mismatch");
            boolean automated=schedule!=null||producer!=null;
            require(automated==(serviceActor!=null),"automation actor presence mismatch");
            this.serviceActor=serviceActor==null?null:text(serviceActor,128);
            if(producer!=null)require(producer.sourceId().equals(route.sourceId())&&producer.scope().equals(route.scopeKey()),
                    "producer source scope differs from route");
            this.familyDigest=digest("eda-task-family-v1",taskId,route.laneId(),this.serviceActor,
                    producer==null?null:producer.namespaceDigest());
            var d=new ReceiverProtocol.Digester("eda-task-definition-v1");
            for(String s:new String[]{familyDigest,sourceVersion,targetVersion,modelVersion,mappingVersion,associationVersion,Extraction.FULL_REFERENCE.name()})d.add(s);
            d.add(Integer.toString(this.triggers.size()));
            for(Trigger t:Trigger.values())if(this.triggers.contains(t))d.add(t.name());
            d.add(schedule==null?null:schedule.digest());d.add(producer==null?null:producer.digest());
            this.version=d.finish();
        }
        public String taskId(){return taskId;}
        public Route route(){return route;}
        public String sourceVersion(){return sourceVersion;}
        public String targetVersion(){return targetVersion;}
        public String modelVersion(){return modelVersion;}
        public String mappingVersion(){return mappingVersion;}
        public Optional<String> associationVersion(){return Optional.ofNullable(associationVersion);}
        public Set<Trigger> triggers(){return triggers;}
        public Optional<Schedule> schedule(){return Optional.ofNullable(schedule);}
        public Optional<ProducerRegistration> producer(){return Optional.ofNullable(producer);}
        public Optional<String> serviceActor(){return Optional.ofNullable(serviceActor);}
        public Extraction extraction(){return Extraction.FULL_REFERENCE;}
        public String familyDigest(){return familyDigest;}
        public String version(){return version;}
    }
    /** A durable registry must preserve the stable task family or allocate a genuinely new task ID. */
    public static void requireSameFamily(Definition previous,Definition next){
        Objects.requireNonNull(previous);Objects.requireNonNull(next);
        require(previous.familyDigest().equals(next.familyDigest()),"task route/producer/actor identity cannot be rebound");
    }

    /**
     * Not authorization and not a reservation. Used for exact durable lookup even
     * when current task version changed or a scheduled occurrence is now too old.
     * Key is suitable syntax for P6's bounded idempotency key; P11 global claim
     * must exist separately, because P6 scopes its storage by principal/lane.
     */
    public static final class Identity {
        private final String taskId,key;
        private final Trigger trigger;
        private Identity(String taskId,Trigger trigger,String key){
            this.taskId=taskId;this.trigger=trigger;this.key=key;
        }
        public String taskId(){return taskId;}
        public Trigger trigger(){return trigger;}
        public String key(){return key;}
        @Override public boolean equals(Object other){return other instanceof Identity i&&key.equals(i.key)&&trigger==i.trigger&&taskId.equals(i.taskId);}
        @Override public int hashCode(){return Objects.hash(taskId,trigger,key);}
    }
    public static Identity manualIdentity(String taskId,String actor,String rawKey){
        text(taskId,128);text(actor,128);
        require(rawKey!=null&&rawKey.matches("[A-Za-z0-9_-]{16,128}"),"bounded manual idempotency key required");
        return new Identity(taskId,Trigger.MANUAL,digest("eda-task-manual-occurrence-v1",taskId,actor,rawKey));
    }
    public static Identity scheduledIdentity(String taskId,Instant occurrence){
        text(taskId,128);instant(occurrence,true);
        return new Identity(taskId,Trigger.SCHEDULE,digest("eda-task-scheduled-occurrence-v1",taskId,Long.toString(occurrence.getEpochSecond())));
    }
    public static Identity pushIdentity(String taskId,String stableProducer,String sourceId,String scope,String messageId){
        text(taskId,128);text(stableProducer,128);text(sourceId,128);text(scope,512);text(messageId,256);
        return new Identity(taskId,Trigger.PUSH,digest("eda-task-push-occurrence-v1",taskId,stableProducer,sourceId,scope,messageId));
    }
    /** Exact producer evidence only: no late source reread or arbitrary payload supplied to the pure identity builder. */
    public record PushEvidence(String producerId,String producerVersion,String sourceId,String scope,String sourceVersion,
                               String messageId,long ordinal,String revision,String snapshotDigest,String coverageDigest,Instant capturedAt){
        public PushEvidence{
            text(producerId,128);hash(producerVersion);text(sourceId,128);text(scope,512);hash(sourceVersion);
            text(messageId,256);require(ordinal>0,"positive source ordinal required");text(revision,128);
            hash(snapshotDigest);hash(coverageDigest);instant(capturedAt,false);
        }
        public String digest(){
            return BusinessTaskOccurrence.digest("eda-task-push-evidence-v1",producerId,producerVersion,sourceId,scope,sourceVersion,
                    messageId,Long.toString(ordinal),revision,snapshotDigest,coverageDigest,capturedAt.toString());
        }
    }
    /** Trusted app-owned and rechecked at every real reservation/read/write; this pure check alone is not an authorization service. */
    @FunctionalInterface public interface ActorVerifier {
        boolean authorize(Definition exactDefinition,Trigger trigger,String actor);
    }
    /**
     * Real app verifier must bind authenticated producer/message ID, source
     * registration/scope, ordinal/revision/snapshot/coverage/capture to durable
     * history and the exact authoritative full snapshot materialization.
     * Reject missing history, replay, message reuse with altered evidence and
     * non-adjacent historical revision relabelling. This class implements no
     * signature/TLS, durable nonce history, source authority, or payload storage.
     */
    @FunctionalInterface public interface ProducerVerifier{
        boolean verifyAuthenticatedFullEvidence(Definition exactDefinition,PushEvidence exactEvidence);
    }
    /** Candidate exclusively from validated methods. No persistence, source read, target writes or checkpoint effects. */
    public static final class Candidate {
        private final Identity identity;
        private final Definition definition;
        private final String actor,evidenceDigest,descriptorDigest;
        private Candidate(Identity identity,Definition definition,String actor,String evidenceDigest){
            this.identity=identity;this.definition=definition;this.actor=actor;
            this.evidenceDigest=hash(evidenceDigest);
            this.descriptorDigest=digest("eda-task-occurrence-descriptor-v1",identity.key(),definition.version(),definition.route().laneId(),actor,evidenceDigest);
        }
        public Identity identity(){return identity;}
        public Definition definition(){return definition;}
        public String actor(){return actor;}
        public String evidenceDigest(){return evidenceDigest;}
        public String descriptorDigest(){return descriptorDigest;}
        public String p6IdempotencyKey(){return identity.key();}
    }
    private static void authorized(Definition definition,Trigger trigger,String actor,ActorVerifier verifier){
        Objects.requireNonNull(definition);Objects.requireNonNull(verifier);text(actor,128);
        require(definition.triggers().contains(trigger),"trigger not enabled");
        require(verifier.authorize(definition,trigger,actor),"task trigger authorization failed");
    }
    /** actor is the authenticated current human operator, not arbitrary caller-supplied principal DTO. */
    public static Candidate manual(Definition definition,String actor,String rawKey,ActorVerifier verifier){
        authorized(definition,Trigger.MANUAL,actor,verifier);
        Identity identity=manualIdentity(definition.taskId(),actor,rawKey);
        return new Candidate(identity,definition,actor,digest("eda-task-manual-evidence-v1",identity.key()));
    }
    /** A fresh scheduled occurrence, independently reproducible for same exact definition. */
    public static Candidate scheduled(Definition definition,Instant occurrence,Instant trustedNow,ActorVerifier verifier){
        String actor=definition.serviceActor().orElseThrow(()->new IllegalArgumentException("service actor required"));
        authorized(definition,Trigger.SCHEDULE,actor,verifier);
        Schedule schedule=definition.schedule().orElseThrow();
        require(schedule.boundary(occurrence),"not an exact UTC interval boundary");
        fresh(occurrence,trustedNow,schedule.maxLateness());
        Identity identity=scheduledIdentity(definition.taskId(),occurrence);
        return new Candidate(identity,definition,actor,digest("eda-task-scheduled-evidence-v1",occurrence.toString()));
    }
    /** A fresh authenticated producer message on the exact task source scope. */
    public static Candidate push(Definition definition,PushEvidence evidence,Instant trustedNow,
                                 ActorVerifier actorVerifier,ProducerVerifier producerVerifier){
        Objects.requireNonNull(evidence);Objects.requireNonNull(producerVerifier);
        String actor=definition.serviceActor().orElseThrow(()->new IllegalArgumentException("service actor required"));
        authorized(definition,Trigger.PUSH,actor,actorVerifier);
        ProducerRegistration p=definition.producer().orElseThrow();
        require(p.producerId().equals(evidence.producerId())&&p.registrationVersion().equals(evidence.producerVersion())
                &&p.sourceId().equals(evidence.sourceId())&&p.scope().equals(evidence.scope())
                &&definition.sourceVersion().equals(evidence.sourceVersion()),"producer/source scope or registration changed");
        fresh(evidence.capturedAt(),trustedNow,p.maxAge());
        require(producerVerifier.verifyAuthenticatedFullEvidence(definition,evidence),"producer full evidence unverified");
        Identity identity=pushIdentity(definition.taskId(),p.producerId(),p.sourceId(),p.scope(),evidence.messageId());
        return new Candidate(identity,definition,actor,evidence.digest());
    }
    /**
     * Compare an exact already-persisted candidate with an incoming candidate.
     * Never allocate a replacement on conflict. Storage must serialize unique
     * occurrence claims across every route/principal/version and persist
     * descriptor+auth provenance before any source read. A mismatching descriptor
     * requires inspecting/resolving the existing historical reservation.
     */
    public enum Comparison { NEW_OCCURRENCE,EXACT_REPLAY,CONFLICT }
    public static Comparison compare(Candidate stored,Candidate incoming){
        Objects.requireNonNull(incoming);
        if(stored==null)return Comparison.NEW_OCCURRENCE;
        if(!stored.identity().equals(incoming.identity()))throw new IllegalArgumentException("lookup identity mismatch");
        return stored.descriptorDigest().equals(incoming.descriptorDigest())?Comparison.EXACT_REPLAY:Comparison.CONFLICT;
    }
}
