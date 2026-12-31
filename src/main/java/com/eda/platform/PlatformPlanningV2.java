package com.eda.platform;

import com.eda.delivery.protocol.PlatformWireV2;
import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.enums.AccessMode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * B2-P1 reference-scoped platform registry, partition ownership, target projection
 * planning, and pure confirmation transition. No database writes or public endpoints.
 * Registrations and principal grants MUST come from trusted server configuration/authentication.
 */
public final class PlatformPlanningV2 {
    public static final int MAX_PROJECTION_KEYS=10000;
    public static final long MAX_PROJECTION_PAYLOAD_BYTES=32L*1024*1024;
    private PlatformPlanningV2(){}
    private static void require(boolean ok,String reason){if(!ok)throw new IllegalArgumentException(reason);}
    private static String id(String value,int max){
        require(value!=null&&!value.isBlank()&&value.equals(value.strip())&&value.length()<=max
                &&value.codePoints().noneMatch(c->Character.isISOControl(c)||c>=0xD800&&c<=0xDFFF),"invalid registered identifier");
        require(value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=max,"registered identifier byte cap");
        return value;
    }
    private static String hash(String value){ReceiverProtocol.requireDigest(value);return value;}

    /** Complete target state, not an arbitrary change list. Link endpoints must exist within this reference partition. */
    public record Entry(Key key,ProjectionPayload payload){
        public Entry{Objects.requireNonNull(key);Objects.requireNonNull(payload);}
    }
    public static final class Projection {
        private final Map<String,Entry> entries;
        private final String digest;
        public Projection(List<Entry> complete){
            Objects.requireNonNull(complete);
            require(complete.size()<=MAX_PROJECTION_KEYS,"reference projection key cap");
            Map<String,Entry> ordered=new TreeMap<>();
            var linkIds=new HashSet<String>();
            long bytes=0;
            int count=0;
            for(Entry e:complete){
                Objects.requireNonNull(e);
                require(++count<=MAX_PROJECTION_KEYS,"reference projection key cap");
                bytes+=e.payload.size();
                require(bytes<=MAX_PROJECTION_PAYLOAD_BYTES&&ordered.putIfAbsent(e.key.identity(),e)==null,
                        "projection payload cap or duplicate identity");
                if(e.key.subject()==Subject.RELATION)
                    require(linkIds.add(e.key.relationId()),"ambiguous stable link identity in reference partition");
            }
            for(Entry e:ordered.values()){
                Key k=e.key;
                if(k.subject()==Subject.RELATION){
                    require(ordered.containsKey(Key.resource(k.container(),k.resourceType(),k.id()).identity())
                                    &&ordered.containsKey(Key.resource(k.targetContainer(),k.targetResourceType(),k.targetId()).identity()),
                            "reference relation endpoint absent");
                }
            }
            this.entries=Collections.unmodifiableMap(ordered);
            var d=new ReceiverProtocol.Digester("eda-platform-projection-state-v2");
            d.add(Integer.toString(ordered.size()));
            for(var e:ordered.entrySet()){d.add(e.getKey());d.add(e.getValue().payload.digest());}
            this.digest=d.finish();
        }
        public static Projection empty(){return new Projection(List.of());}
        public Map<String,Entry> entries(){return entries;}
        public String digest(){return digest;}
    }

    /** Trusted, configured *reference* adapter only. Ordinal is server/adapter-issued monotonic evidence.
     * Not source-native DELTA or production authority; the public API must never construct this from client data.
     */
    public record FullReferenceObservation(String sourceId,String scopeKey,String registrationVersion,
                                           long ordinal,String revision,Projection sourceProjection) {
        public FullReferenceObservation {
            id(sourceId,128);id(scopeKey,512);id(registrationVersion,128);id(revision,96);
            require(ordinal>0,"source ordinal required");
            Objects.requireNonNull(sourceProjection);
        }
        String frozenRevision(){return ordinal+":"+revision;}
    }

    @FunctionalInterface
    public interface ReferenceSource {
        FullReferenceObservation readComplete(String exactRegisteredScope);
    }
    @FunctionalInterface
    public interface ProjectionMapper {
        /** Mapping only payload, not key selection/filter. Throwing aborts the whole plan. */
        ProjectionPayload map(Key key,ProjectionPayload sourceValue);
    }
    /** Configured authenticated transport. A wire checksum alone does not authenticate any receiver. */
    public interface TargetTransport {
        Optional<TerminalEvidence> terminal(Claim exactClaim);
        void claim(Claim exactClaim);
        String apply(Claim exactClaim,Batch batch);
        TerminalEvidence finish(Claim exactClaim);
        TerminalEvidence abort(Claim exactClaim);
    }

    public record SourceRegistration(String sourceId,String version,AccessMode mode,Set<String> exactScopes,ReferenceSource port){
        public SourceRegistration{
            id(sourceId,128);id(version,128);Objects.requireNonNull(mode);Objects.requireNonNull(port);
            exactScopes=Set.copyOf(exactScopes);require(!exactScopes.isEmpty()&&exactScopes.size()<=1000,"reference source scope cap");
            for(String scope:exactScopes)id(scope,512);
        }
    }
    public record TargetRegistration(String targetId,String version,String physicalId,String partition,TargetTransport port){
        public TargetRegistration{
            id(targetId,128);id(version,128);id(physicalId,128);id(partition,128);Objects.requireNonNull(port);
        }
    }
    public record MapperRegistration(String version,ProjectionMapper mapper){
        public MapperRegistration{id(version,128);Objects.requireNonNull(mapper);}
    }
    public record Selection(String sourceId,String scopeKey,AccessMode mode,String targetId){
        public Selection{id(sourceId,128);id(scopeKey,512);Objects.requireNonNull(mode);id(targetId,128);}
    }
    public enum Permission { PLAN,EXECUTE,OBSERVE,ABORT,RECONCILE }
    public record Grant(Selection selection,Permission permission){
        public Grant{Objects.requireNonNull(selection);Objects.requireNonNull(permission);}
    }
    /** Must represent a freshly authenticated server-side principal with current grants. */
    public record Principal(String id,Set<Grant> grants){
        public Principal{PlatformPlanningV2.id(id,128);grants=Set.copyOf(grants);require(grants.size()<=10000,"grant cap");}
    }
    public static final class Binding {
        private final SourceRegistration source;
        private final TargetRegistration target;
        private final MapperRegistration mapping;
        private final Route route;
        public Binding(SourceRegistration source,String scope,TargetRegistration target,MapperRegistration mapping){
            this.source=Objects.requireNonNull(source);this.target=Objects.requireNonNull(target);
            this.mapping=Objects.requireNonNull(mapping);
            require(source.exactScopes.contains(scope),"unregistered source scope");
            this.route=new Route(source.sourceId,scope,source.mode,target.targetId,target.physicalId,target.partition);
        }
        /** Trusted registry uses identical source/target registration objects across immutable mapping history. */
        public Binding withMapping(MapperRegistration replacement){return new Binding(source,route.scopeKey(),target,replacement);}
        public Route route(){return route;}
        public Selection selection(){return new Selection(route.sourceId(),route.scopeKey(),route.accessMode(),route.targetId());}
        public String sourceVersion(){return source.version;}
        public String targetVersion(){return target.version;}
        public String mappingVersion(){return mapping.version;}
    }
    public static final class Catalog {
        private record VersionKey(Route route,String source,String target,String mapping){}
        private final Map<Selection,Binding> bindings;
        private final Map<VersionKey,Binding> versions;
        private static VersionKey version(Binding b){return new VersionKey(b.route,b.sourceVersion(),b.targetVersion(),b.mappingVersion());}
        private static VersionKey version(Plan p){return new VersionKey(p.route(),p.sourceRegistrationVersion(),p.targetRegistrationVersion(),p.mappingVersion());}
        private static void contentAddressed(VersionKey key){hash(key.source);hash(key.target);hash(key.mapping);}
        public Catalog(List<Binding> registered){this(registered,List.of());}
        /**
         * Historical configuration must come from a trusted server-owned immutable configuration
         * catalog. Exact content-addressed version identity is checked; port construction is the trust boundary.
         */
        public Catalog(List<Binding> registered,List<Binding> historical){
            Objects.requireNonNull(registered);Objects.requireNonNull(historical);
            require(historical.size()<=1000,"historical registry cap");
            require(registered.size()<=1000,"reference route cap");
            Map<Selection,Binding> routes=new LinkedHashMap<>();
            record Physical(String target,String partition){}
            var physical=new HashSet<Physical>();
            Map<String,SourceRegistration> sources=new LinkedHashMap<>();
            Map<String,TargetRegistration> targets=new LinkedHashMap<>();
            int count=0;
            for(Binding b:registered){
                require(++count<=1000&&b!=null,"reference route cap");
                require(routes.putIfAbsent(b.selection(),b)==null,"duplicate configured route");
                require(physical.add(new Physical(b.target.physicalId,b.target.partition)),"target physical partition already owned");
                var previousSource=sources.putIfAbsent(b.source.sourceId,b.source);
                require(previousSource==null||previousSource==b.source,"conflicting source registration");
                var previousTarget=targets.putIfAbsent(b.target.targetId,b.target);
                require(previousTarget==null||previousTarget==b.target,"conflicting target registration");
            }
            this.bindings=Map.copyOf(routes);
            var all=new LinkedHashMap<VersionKey,Binding>();
            for(Binding b:routes.values())all.put(version(b),b);
            int retained=0;
            for(Binding b:historical){
                require(++retained<=1000&&b!=null,"historical registry cap");
                Binding current=routes.get(b.selection());
                require(current!=null&&current.route.equals(b.route),"historical route is not same physical partition");
                VersionKey key=version(b);contentAddressed(key);
                var prior=all.putIfAbsent(key,b);
                require(prior==null||prior==b,"conflicting retained registered version");
            }
            // Component identity is versioned independently, not only within a route/version tuple.
            record Component(String id,String version){}
            var sourceComponents=new LinkedHashMap<Component,SourceRegistration>();
            var targetComponents=new LinkedHashMap<Component,TargetRegistration>();
            var mapperComponents=new LinkedHashMap<Component,MapperRegistration>();
            for(Binding b:all.values()){
                var src=sourceComponents.putIfAbsent(new Component(b.source.sourceId,b.source.version),b.source);
                var dst=targetComponents.putIfAbsent(new Component(b.target.targetId,b.target.version),b.target);
                var map=mapperComponents.putIfAbsent(new Component(b.route.laneId(),b.mapping.version),b.mapping);
                require((src==null||src==b.source)&&(dst==null||dst==b.target)&&(map==null||map==b.mapping),
                        "conflicting immutable component version across history");
            }
            this.versions=Map.copyOf(all);
        }
        /** Server-side startup validation; not exposed as an unfiltered public catalog. */
        public List<Binding> currentBindings(){return List.copyOf(bindings.values());}
        public Binding authorize(Principal principal,Selection selection,Permission permission){
            Objects.requireNonNull(principal);
            require(principal.grants.contains(new Grant(selection,permission)),"route permission denied");
            Binding b=bindings.get(selection);
            require(b!=null,"route not registered");
            return b;
        }
        private Binding authorizeFrozen(Principal principal,FrozenRun run,Permission permission){
            Binding active=authorize(principal,run.selection,permission);
            Plan p=run.manifest.plan();
            Binding b=versions.get(version(p));
            require(b!=null&&active.route.equals(b.route),"frozen historical registration unavailable");
            if(permission==Permission.EXECUTE){
                require(principal.id.equals(run.initiatingPrincipal)
                                &&principal.grants.contains(new Grant(run.selection,Permission.PLAN)),
                        "initiating principal must retain planning and execution grants");
            }
            // In-process reference plans retain the exact original binding; verified restart
            // materialization binds a newly resolved trusted content-addressed historical registration.
            require(b==run.binding&&b.route.equals(p.route())&&b.sourceVersion().equals(p.sourceRegistrationVersion())
                    &&b.targetVersion().equals(p.targetRegistrationVersion())&&b.mappingVersion().equals(p.mappingVersion()),
                    "frozen registration or physical target changed; explicit reconciliation required");
            return b;
        }

        /** Restore only a private verified JDBC materialization. No source read or remapping. */
        public FrozenRun restore(Principal principal,JdbcPlatformLedger origin,JdbcPlatformLedger.VerifiedFrozen frozen,
                                 Permission permission){
            require(permission!=Permission.PLAN&&frozen.belongsTo(origin),"invalid trusted restart request");
            Manifest m=frozen.manifest();Plan p=m.plan();Route r=p.route();
            Selection selection=new Selection(r.sourceId(),r.scopeKey(),r.accessMode(),r.targetId());
            Binding active=authorize(principal,selection,permission);
            if(permission==Permission.EXECUTE)
                require(principal.id.equals(frozen.principal())&&principal.grants.contains(new Grant(selection,Permission.PLAN)),
                        "initiating principal must retain planning and execution grants");
            VersionKey key=version(p);contentAddressed(key);
            Binding b=versions.get(key);
            require(b!=null&&active.route.equals(b.route)&&r.equals(b.route),"exact historical content-addressed binding unavailable");
            Checkpoint prior=frozen.prior();Projection next=frozen.next();
            require(prior.route.equals(r)&&prior.consumed==m.sequence()-1&&prior.successfulSequence==p.priorSuccessSequence()
                    &&Objects.equals(prior.projection==null?null:prior.projection.digest(),p.priorProjectionDigest())
                    &&next.digest().equals(p.nextProjectionDigest())&&p.sourceSnapshotDigest().equals(frozen.sourceDigest())
                    &&p.sourceRevision().equals(frozen.sourceOrdinal()+":"+frozen.sourceRevision())
                    &&p.sourceRegistrationVersion().equals(frozen.sourceVersion()),"verified historical checkpoint/plan mismatch");
            JdbcPlatformLedger.verifyTransform(m,prior.projection==null?Projection.empty():prior.projection,next);
            return new FrozenRun(b,selection,frozen.principal(),prior,m,frozen.sourceOrdinal(),frozen.sourceRevision(),
                    frozen.sourceVersion(),frozen.sourceDigest(),next);
        }

        /** Explicit authorized read-only reference observation for metadata; no lane or target mutation. */
        public FullReferenceObservation observeReference(Principal principal,Selection selection){
            Binding b=authorize(principal,selection,Permission.OBSERVE);
            FullReferenceObservation obs=Objects.requireNonNull(b.source.port.readComplete(b.route.scopeKey()));
            require(obs.sourceId.equals(b.route.sourceId())&&obs.scopeKey.equals(b.route.scopeKey())
                    &&obs.registrationVersion.equals(b.source.version),"source observation boundary mismatch");
            return obs;
        }

        /**
         * Pure planning. Read only through configured reference adapter; it must prove complete synthetic snapshot.
         * Incomplete read, mapping exception or oversize fails before a candidate is returned.
         */
        public FrozenRun plan(Principal principal,Selection selection,Checkpoint checkpoint,String batchId){
            Binding b=authorize(principal,selection,Permission.PLAN);
            require(b.route.equals(checkpoint.route),"checkpoint route mismatch");
            require(checkpoint.successfulSequence==0||b.source.version.equals(checkpoint.sourceRegistrationVersion),
                    "source registration changed; reconcile ordinal lineage explicitly");
            long sequence=Math.addExact(checkpoint.consumed,1);
            FullReferenceObservation obs=Objects.requireNonNull(b.source.port.readComplete(b.route.scopeKey()));
            require(obs.sourceId.equals(b.route.sourceId())&&obs.scopeKey.equals(b.route.scopeKey())
                    &&obs.registrationVersion.equals(b.source.version),"source observation boundary mismatch");
            String sourceDigest=obs.sourceProjection.digest();
            if(checkpoint.successfulSequence>0){
                require(obs.ordinal>=checkpoint.sourceOrdinal,"source revision regressed");
                if(obs.ordinal==checkpoint.sourceOrdinal)
                    require(obs.revision.equals(checkpoint.sourceRevision)&&sourceDigest.equals(checkpoint.sourceDigest),
                            "same source ordinal has different revision/evidence");
                else require(!obs.revision.equals(checkpoint.sourceRevision),"source revision reused");
            }
            var mapped=new ArrayList<Entry>();
            long mappedBytes=0;
            for(Entry e:obs.sourceProjection.entries.values()){
                ProjectionPayload payload=Objects.requireNonNull(b.mapping.mapper.map(e.key,e.payload),"mapping returned no payload");
                mappedBytes=Math.addExact(mappedBytes,payload.size());
                require(mappedBytes<=MAX_PROJECTION_PAYLOAD_BYTES,"mapped projection aggregate payload cap");
                mapped.add(new Entry(e.key,payload));
            }
            Projection next=new Projection(mapped);
            Projection old=checkpoint.successfulSequence==0?Projection.empty():checkpoint.projection;
            require(next.entries.keySet().equals(obs.sourceProjection.entries.keySet()),"mapper changed logical key set");
            Plan p=new Plan(b.route,b.source.version,b.target.version,b.mapping.version,obs.frozenRevision(),sourceDigest,
                    checkpoint.successfulSequence,checkpoint.successfulSequence==0?null:old.digest(),next.digest());
            var events=new ArrayList<Event>();
            var keys=new java.util.TreeSet<>(old.entries.keySet());keys.addAll(next.entries.keySet());
            for(String key:keys){
                Entry before=old.entries.get(key),after=next.entries.get(key);
                if(before!=null&&after!=null&&before.payload.equals(after.payload))continue;
                require(events.size()<PlatformWireV2.MAX_EVENTS,"reference change count cap");
                Operation op=before==null?Operation.CREATE:after==null?Operation.DELETE:Operation.UPDATE;
                events.add(new Event(p,sequence,batchId,after==null?before.key:after.key,op,
                        before==null?null:before.payload.digest(),after==null?null:after.payload));
            }
            events.sort(Comparator.comparingInt(Event::phase).thenComparing(e->e.key().identity()));
            List<Batch> batches=new ArrayList<>();
            List<Event> current=new ArrayList<>();
            long bytes=0;
            for(Event e:events){
                long n=e.after()==null?0:e.after().size();
                if(!current.isEmpty()&&(current.size()>=PlatformWireV2.MAX_BATCH_EVENTS||bytes+n>PlatformWireV2.MAX_BATCH_PAYLOAD_BYTES)){
                    batches.add(new Batch(batches.size(),current));current=new ArrayList<>();bytes=0;
                }
                current.add(e);bytes+=n;
            }
            if(!current.isEmpty())batches.add(new Batch(batches.size(),current));
            Manifest manifest=new Manifest(p,sequence,batchId,batches);
            return new FrozenRun(b,selection,principal.id,checkpoint,manifest,obs.ordinal,obs.revision,obs.registrationVersion,
                    sourceDigest,next);
        }

        public void checkPermission(Principal principal,FrozenRun run,Permission permission){
            require(permission!=Permission.PLAN,"invalid frozen run permission check");
            authorizeFrozen(principal,run,permission);
        }
        private void exactActive(FrozenRun run,Claim claim,Checkpoint actual){
            require(claim.manifest().equals(run.manifest)&&actual.sameState(run.prior),"stale local checkpoint or manifest");
        }
        /** Reference calls only; caller MUST own durable lane fence and hold persisted immutable plan. */
        public void claim(Principal principal,FrozenRun run,Claim claim,Checkpoint actual){
            Binding b=authorizeFrozen(principal,run,Permission.EXECUTE);exactActive(run,claim,actual);
            b.target.port.claim(claim);
        }
        /** Reference receiver claim only reserves/stages and has no visible business effect. */
        public void claimForAbort(Principal principal,FrozenRun run,Claim claim,Checkpoint actual){
            Binding b=authorizeFrozen(principal,run,Permission.ABORT);exactActive(run,claim,actual);
            b.target.port.claim(claim);
        }
        public void apply(Principal principal,FrozenRun run,Claim claim,Checkpoint actual,Batch batch){
            Binding b=authorizeFrozen(principal,run,Permission.EXECUTE);exactActive(run,claim,actual);
            require(batch.ordinal()<run.manifest.batches().size()&&run.manifest.batches().get(batch.ordinal()).equals(batch),
                    "batch differs from frozen manifest");
            require(batch.digest().equals(b.target.port.apply(claim,batch)),"receiver batch digest differs");
        }
        public TerminalEvidence finish(Principal principal,FrozenRun run,Claim claim,Checkpoint actual){
            Binding b=authorizeFrozen(principal,run,Permission.EXECUTE);exactActive(run,claim,actual);
            TerminalEvidence receipt=b.target.port.finish(claim);receipt.verifyExact(claim,TerminalKind.FINISHED);return receipt;
        }
        public TerminalEvidence abort(Principal principal,FrozenRun run,Claim claim,Checkpoint actual){
            Binding b=authorizeFrozen(principal,run,Permission.ABORT);exactActive(run,claim,actual);
            TerminalEvidence receipt=b.target.port.abort(claim);receipt.verifyExact(claim,TerminalKind.ABORTED);return receipt;
        }
        public Optional<TerminalEvidence> existingTerminal(Principal principal,FrozenRun run,Claim claim,Permission permission){
            require(permission==Permission.EXECUTE||permission==Permission.ABORT||permission==Permission.OBSERVE||permission==Permission.RECONCILE,
                    "invalid terminal lookup permission");
            Binding b=authorizeFrozen(principal,run,permission);
            require(claim.manifest().equals(run.manifest),"manifest differs from frozen run");
            var receipt=b.target.port.terminal(claim);receipt.ifPresent(e->e.verifyExact(claim));return receipt;
        }
        public Optional<TerminalEvidence> observe(Principal principal,FrozenRun run,Claim claim){
            return existingTerminal(principal,run,claim,Permission.OBSERVE);
        }

        /** Read authenticated registered receiver's exact existing terminal; calculate next local state without persisting. */
        public Confirmation confirm(Principal principal,FrozenRun run,Claim claim,Checkpoint actual,TerminalKind expected){
            // Reconciliation reads only an irreversible existing terminal and calculates CAS;
            // it must remain available to a separately authorized operator after initiator revocation.
            Permission permission=principal.grants.contains(new Grant(run.selection,Permission.RECONCILE))
                    ?Permission.RECONCILE:expected==TerminalKind.FINISHED?Permission.EXECUTE:Permission.ABORT;
            Binding b=authorizeFrozen(principal,run,permission);
            exactActive(run,claim,actual);
            TerminalEvidence receipt=b.target.port.terminal(claim).orElseThrow(()->new IllegalStateException("exact terminal not yet available"));
            receipt.verifyExact(claim,expected);
            Checkpoint next=expected==TerminalKind.FINISHED?
                    new Checkpoint(actual.route,run.manifest.sequence(),run.manifest.sequence(),run.sourceOrdinal,
                            run.sourceRevision,run.sourceRegistrationVersion,run.sourceDigest,b.mapping.version,run.next):
                    new Checkpoint(actual.route,run.manifest.sequence(),actual.successfulSequence,actual.sourceOrdinal,
                            actual.sourceRevision,actual.sourceRegistrationVersion,actual.sourceDigest,actual.mappingVersion,actual.projection);
            return new Confirmation(actual,next,receipt);
        }
    }

    /** Distinguishes no prior successful state from a successful empty projection. */
    public record Checkpoint(Route route,long consumed,long successfulSequence,long sourceOrdinal,String sourceRevision,
                             String sourceRegistrationVersion,String sourceDigest,String mappingVersion,Projection projection){
        public Checkpoint{
            Objects.requireNonNull(route);
            require(consumed>=0&&successfulSequence>=0&&successfulSequence<=consumed,"invalid target checkpoint sequence");
            if(successfulSequence==0){
                require(sourceOrdinal==0&&sourceRevision==null&&sourceRegistrationVersion==null&&sourceDigest==null
                        &&mappingVersion==null&&projection==null,"initial or aborted lane cannot have successful projection");
            }else{
                require(sourceOrdinal>0,"invalid target source ordinal");id(sourceRevision,96);id(sourceRegistrationVersion,128);
                hash(sourceDigest);id(mappingVersion,128);Objects.requireNonNull(projection);
            }
        }
        public static Checkpoint initial(Route route){return new Checkpoint(route,0,0,0,null,null,null,null,null);}
        public boolean sameState(Checkpoint other){
            return other!=null&&route.equals(other.route)&&consumed==other.consumed&&successfulSequence==other.successfulSequence
                    &&sourceOrdinal==other.sourceOrdinal&&Objects.equals(sourceRevision,other.sourceRevision)
                    &&Objects.equals(sourceRegistrationVersion,other.sourceRegistrationVersion)&&Objects.equals(sourceDigest,other.sourceDigest)
                    &&Objects.equals(mappingVersion,other.mappingVersion)
                    &&Objects.equals(projection==null?null:projection.digest(),other.projection==null?null:other.projection.digest());
        }
    }
    public static final class FrozenRun {
        private final Binding binding;
        private final Selection selection;
        private final String initiatingPrincipal;
        private final Checkpoint prior;
        private final Manifest manifest;
        private final long sourceOrdinal;
        private final String sourceRevision,sourceRegistrationVersion,sourceDigest;
        private final Projection next;
        private FrozenRun(Binding binding,Selection selection,String initiatingPrincipal,Checkpoint prior,Manifest manifest,long sourceOrdinal,
                          String sourceRevision,String sourceRegistrationVersion,String sourceDigest,Projection next){
            this.binding=binding;this.selection=selection;this.initiatingPrincipal=initiatingPrincipal;this.prior=prior;this.manifest=manifest;
            this.sourceOrdinal=sourceOrdinal;this.sourceRevision=sourceRevision;this.sourceRegistrationVersion=sourceRegistrationVersion;
            this.sourceDigest=sourceDigest;this.next=next;
        }
        public Selection selection(){return selection;}
        public String initiatingPrincipal(){return initiatingPrincipal;}
        public Checkpoint prior(){return prior;}
        public Manifest manifest(){return manifest;}
        public Projection next(){return next;}
        public long sourceOrdinal(){return sourceOrdinal;}
        public String sourceRevision(){return sourceRevision;}
        public String sourceRegistrationVersion(){return sourceRegistrationVersion;}
        public String sourceDigest(){return sourceDigest;}
        public Claim claim(long epoch){return new Claim(manifest,epoch);}
    }
    /** A transaction adapter MUST CAS before->after plus immutable terminal evidence, never advance on this value alone. */
    public static final class Confirmation {
        private final Checkpoint before,after;
        private final TerminalEvidence receipt;
        private Confirmation(Checkpoint before,Checkpoint after,TerminalEvidence receipt){
            this.before=before;this.after=after;this.receipt=receipt;
        }
        public Checkpoint before(){return before;}
        public Checkpoint after(){return after;}
        public TerminalEvidence receipt(){return receipt;}
    }
}
