package com.eda.platform;

import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.enums.AccessMode;
import com.eda.platform.PlatformPlanningV2.*;
import javax.sql.DataSource;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HexFormat;
import java.util.Objects;
import java.util.TimeZone;
import java.util.UUID;

/**
 * B2-P3 PostgreSQL-only reference durable ledger implementation. Requires explicit
 * independently validated v2 migration and version marker; never initializes schema.
 * No receiver communication inside SQL transactions. Actual PostgreSQL JDBC and clock/CAS
 * tests are required before enabling this in EDA. Current-process trusted Confirmation only.
 */
public final class JdbcPlatformLedger {
    public static final String SCHEMA_VERSION="v2-p4-reference";
    private static final int MAX_PLANS=1000,MAX_PROJECTIONS=2000;
    private static final long MAX_RETAINED_HEX_CHARS=128L*1024*1024;
    private static final long MAX_LEASE_SECONDS=120;
    private final DataSource dataSource;
    public JdbcPlatformLedger(DataSource dataSource){this.dataSource=Objects.requireNonNull(dataSource);}
    @FunctionalInterface private interface Work<T>{T doWork(Connection db)throws SQLException;}
    @FunctionalInterface private interface Mapper<T>{T map(ResultSet rs)throws SQLException;}
    private static void check(boolean condition,String message){if(!condition)throw new IllegalArgumentException(message);}
    private static Calendar utc(){return Calendar.getInstance(TimeZone.getTimeZone("UTC"));}
    private <T>T tx(Work<T> work){
        try(Connection db=dataSource.getConnection()){
            check("PostgreSQL".equals(db.getMetaData().getDatabaseProductName()),"PostgreSQL clock/locking contract required");
            db.setAutoCommit(false);
            try{
                update(db,"SET LOCAL TIME ZONE 'UTC'");
                String marker=one(db,"SELECT version_name FROM eda_v2_schema_version WHERE singleton=1",r->r.getString(1));
                check(SCHEMA_VERSION.equals(marker),"explicit validated v2 schema marker required");
                T result=work.doWork(db);db.commit();return result;
            }catch(SQLException|RuntimeException|Error failure){
                try{db.rollback();}catch(SQLException rollback){failure.addSuppressed(rollback);}
                throw failure;
            }
        }catch(SQLException failure){
            // commit may have succeeded before response failure. Reload the same immutable
            // operation; never infer rollback or allocate a new sequence from this exception.
            throw new IllegalStateException("ledger SQL outcome unconfirmed; reconcile exact operation",failure);
        }
    }
    private static PreparedStatement stmt(Connection db,String sql,Object... params)throws SQLException{
        PreparedStatement p=db.prepareStatement(sql);
        try{
            if(sql.stripLeading().startsWith("SELECT"))p.setFetchSize(64);
            for(int i=0;i<params.length;i++){
                Object v=params[i];
                if(v instanceof Instant t)p.setTimestamp(i+1,Timestamp.from(t),utc());else p.setObject(i+1,v);
            }
            return p;
        }catch(SQLException failure){p.close();throw failure;}
    }
    private static int update(Connection db,String sql,Object... params)throws SQLException{
        try(var p=stmt(db,sql,params)){return p.executeUpdate();}
    }
    private static void exactly(int n){check(n==1,"ledger concurrent or missing row");}
    private static <T>T optional(Connection db,String sql,Mapper<T> row,Object... params)throws SQLException{
        try(var p=stmt(db,sql,params);var rs=p.executeQuery()){
            if(!rs.next())return null;T value=row.map(rs);check(!rs.next(),"duplicate durable row");return value;
        }
    }
    private static <T>T one(Connection db,String sql,Mapper<T> row,Object... params)throws SQLException{
        T value=optional(db,sql,row,params);check(value!=null,"durable row missing");return value;
    }
    private static long count(Connection db,String sql,Object... params)throws SQLException{
        return one(db,sql,rs->rs.getLong(1),params);
    }
    private static Instant wallClock(Connection db)throws SQLException{
        // PostgreSQL CURRENT_TIMESTAMP is transaction-start time. Use *post-lock* actual DB wall clock.
        return one(db,"SELECT clock_timestamp()",r->r.getTimestamp(1,utc()).toInstant());
    }
    private static String hex(byte[] b){return HexFormat.of().formatHex(b);}
    private static byte[] unhex(String value,int cap){
        check(value!=null&&value.length()<=2L*cap&&value.length()%2==0,"durable hex length");
        for(int i=0;i<value.length();i++){char c=value.charAt(i);check(c>='0'&&c<='9'||c>='a'&&c<='f',"noncanonical durable hex");}
        return HexFormat.of().parseHex(value);
    }
    private static String label(String value){
        check(value!=null&&value.matches("[A-Za-z0-9_-]{1,128}"),"invalid service-owned identifier");return value;
    }
    private static long ttl(Duration ttl){
        check(ttl!=null&&!ttl.isNegative()&&!ttl.isZero()&&ttl.getNano()==0&&ttl.getSeconds()<=MAX_LEASE_SECONDS,"bounded lease required");
        return ttl.getSeconds();
    }
    private static Route route(Connection db,String lane)throws SQLException{
        ReceiverProtocol.requireDigest(lane);
        Route r=one(db,"""
                SELECT r.source_id,r.scope_key,s.access_mode,r.target_id,t.physical_identity,t.partition_id
                FROM eda_v2_route r JOIN eda_v2_source_identity s ON s.source_id=r.source_id
                JOIN eda_v2_target_identity t ON t.target_id=r.target_id WHERE r.lane_id=?
                """,rs->new Route(rs.getString(1),rs.getString(2),AccessMode.valueOf(rs.getString(3)),
                rs.getString(4),rs.getString(5),rs.getString(6)),lane);
        check(r.laneId().equals(lane),"physical route identity mismatch");return r;
    }
    /** Explicit durable content-addressed registration policy. Reference version labels are not enough here. */
    private static void registrations(Connection db,Plan p)throws SQLException{
        for(String version:new String[]{p.sourceRegistrationVersion(),p.targetRegistrationVersion(),p.mappingVersion()})
            ReceiverProtocol.requireDigest(version);
        String source=one(db,"SELECT config_digest FROM eda_v2_source_registration WHERE source_id=? AND registration_version=?",
                r->r.getString(1),p.route().sourceId(),p.sourceRegistrationVersion());
        String target=one(db,"SELECT config_digest FROM eda_v2_target_registration WHERE target_id=? AND registration_version=?",
                r->r.getString(1),p.route().targetId(),p.targetRegistrationVersion());
        String mapping=one(db,"SELECT mapping_digest FROM eda_v2_mapping_registration WHERE lane_id=? AND mapping_version=?",
                r->r.getString(1),p.route().laneId(),p.mappingVersion());
        check(source.equals(p.sourceRegistrationVersion())&&target.equals(p.targetRegistrationVersion())
                &&mapping.equals(p.mappingVersion()),"untrusted mutable registration version");
    }
    private record Cp(String source,long consumed,long success,long ordinal,String revision,String sourceVersion,String sourceDigest,
                      String mapping,String projection,long epoch,long cas){}
    private static Cp checkpoint(Connection db,Route route)throws SQLException{
        Cp c=one(db,"""
                SELECT source_id,consumed_sequence,successful_sequence,successful_source_ordinal,successful_source_revision,
                successful_source_registration_version,successful_source_digest,successful_mapping_version,successful_projection_digest,last_epoch,cas_version
                FROM eda_v2_checkpoint WHERE lane_id=? FOR UPDATE
                """,r->new Cp(r.getString(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getString(5),r.getString(6),
                r.getString(7),r.getString(8),r.getString(9),r.getLong(10),r.getLong(11)),route.laneId());
        check(c.source.equals(route.sourceId())&&0<=c.success&&c.success<=c.consumed&&c.epoch>=0&&c.cas>=0,
                "checkpoint identity/sequence mismatch");return c;
    }
    private static void match(Cp db,Checkpoint expected,Route route){
        check(expected.route().equals(route)&&db.consumed==expected.consumed()&&db.success==expected.successfulSequence()
                &&db.ordinal==expected.sourceOrdinal()&&Objects.equals(db.revision,expected.sourceRevision())
                &&Objects.equals(db.sourceVersion,expected.sourceRegistrationVersion())&&Objects.equals(db.sourceDigest,expected.sourceDigest())
                &&Objects.equals(db.mapping,expected.mappingVersion())
                &&Objects.equals(db.projection,expected.projection()==null?null:expected.projection().digest()),"checkpoint CAS mismatch");
    }
    private record StoredProjection(long entries,long payloadBytes,String wire){}
    private static StoredProjection projectionRow(Connection db,String lane,String digest)throws SQLException{
        return optional(db,"""
                SELECT entry_count,payload_bytes,projection_wire_hex FROM eda_v2_projection
                WHERE lane_id=? AND projection_digest=? AND octet_length(projection_wire_hex)<=?
                """,r->new StoredProjection(r.getLong(1),r.getLong(2),r.getString(3)),lane,digest,
                PlatformStoredCodec.MAX_PROJECTION_BYTES*2);
    }
    private static Projection loadProjection(Connection db,String lane,String digest)throws SQLException{
        StoredProjection row=projectionRow(db,lane,digest);
        check(row!=null&&row.entries>=0&&row.entries<=PlatformPlanningV2.MAX_PROJECTION_KEYS
                &&row.payloadBytes>=0&&row.payloadBytes<=PlatformPlanningV2.MAX_PROJECTION_PAYLOAD_BYTES,"projection row missing/cap");
        Projection p=PlatformStoredCodec.decodeProjection(unhex(row.wire,PlatformStoredCodec.MAX_PROJECTION_BYTES));
        long actualBytes=p.entries().values().stream().mapToLong(e->e.payload().size()).sum();
        check(p.digest().equals(digest)&&row.entries==p.entries().size()&&row.payloadBytes==actualBytes,"projection row digest/count drift");
        check(count(db,"SELECT COUNT(*) FROM eda_v2_projection_entry WHERE lane_id=? AND projection_digest=?",lane,digest)==row.entries,
                "projection entry count drift");
        long expectedHex=p.entries().values().stream().mapToLong(e->2L*(PlatformStoredCodec.encodeKey(e.key()).length+e.payload().size())).sum();
        check(count(db,"SELECT COALESCE(SUM(octet_length(key_wire_hex)+octet_length(payload_wire_hex)),0) FROM eda_v2_projection_entry WHERE lane_id=? AND projection_digest=?",
                lane,digest)==expectedHex,"projection redundant row byte drift");
        try(var q=stmt(db,"""
                SELECT logical_key_digest,key_wire_hex,payload_wire_hex,payload_digest FROM eda_v2_projection_entry
                  WHERE lane_id=? AND projection_digest=? AND octet_length(key_wire_hex)<=16384 AND octet_length(payload_wire_hex)<=524288
                  ORDER BY logical_key_digest COLLATE "C" LIMIT 10001
                """,lane,digest);var rs=q.executeQuery()){
            for(Entry e:p.entries().values()){
                check(rs.next()&&rs.getString(1).equals(e.key().identity())
                        &&rs.getString(2).equals(hex(PlatformStoredCodec.encodeKey(e.key())))
                        &&rs.getString(3).equals(hex(e.payload().bytes()))&&rs.getString(4).equals(e.payload().digest()),"projection entry drift");
            }
            check(!rs.next(),"extra projection entry");
        }
        return p;
    }
    private static void saveProjection(Connection db,String lane,Projection p)throws SQLException{
        if(projectionRow(db,lane,p.digest())!=null){
            check(Arrays.equals(PlatformStoredCodec.encodeProjection(loadProjection(db,lane,p.digest())),PlatformStoredCodec.encodeProjection(p)),
                    "projection digest reused with different content");return;
        }
        check(count(db,"SELECT COUNT(*) FROM eda_v2_projection WHERE lane_id=?",lane)<MAX_PROJECTIONS,"reference projection retention cap; no implicit eviction");
        long total=p.entries().values().stream().mapToLong(e->e.payload().size()).sum();
        exactly(update(db,"INSERT INTO eda_v2_projection VALUES (?,?,?,?,?)",lane,p.digest(),p.entries().size(),total,
                hex(PlatformStoredCodec.encodeProjection(p))));
        for(Entry e:p.entries().values()){
            exactly(update(db,"INSERT INTO eda_v2_projection_entry VALUES (?,?,?,?,?,?)",lane,p.digest(),e.key().identity(),
                    hex(PlatformStoredCodec.encodeKey(e.key())),hex(e.payload().bytes()),e.payload().digest()));
        }
    }
    private record StoredPlan(String runId,String principal,String source,String target,String sourceVersion,String targetVersion,
                              String mapping,long ordinal,String revision,String sourceDigest,long priorSuccess,String priorProjection,
                              String nextProjection,String batch,String planDigest,String manifestDigest,String manifestWire,int batchCount,
                              long epoch,String owner,Instant lease,String state,long priorOrdinal,String priorRevision,
                              String priorSourceVersion,String priorSourceDigest,String priorMapping,String priorCheckpointDigest){}
    private static StoredPlan storedPlan(Connection db,String lane,long seq)throws SQLException{
        return optional(db,"""
                SELECT service_run_id,initiating_principal,source_id,target_id,source_registration_version,target_registration_version,
                mapping_version,source_ordinal,source_revision,source_digest,prior_successful_sequence,prior_projection_digest,next_projection_digest,
                batch_id,plan_digest,manifest_digest,manifest_wire_hex,batch_count,current_epoch,owner_id,lease_until,state,
                prior_source_ordinal,prior_source_revision,prior_source_registration_version,prior_source_digest,prior_mapping_version,prior_checkpoint_digest
                FROM eda_v2_plan WHERE lane_id=? AND candidate_sequence=? AND octet_length(manifest_wire_hex)<=? FOR UPDATE
                """,r->{Timestamp lease=r.getTimestamp(21,utc());return new StoredPlan(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getString(6),r.getString(7),r.getLong(8),r.getString(9),r.getString(10),r.getLong(11),r.getString(12),
                r.getString(13),r.getString(14),r.getString(15),r.getString(16),r.getString(17),r.getInt(18),r.getLong(19),r.getString(20),
                lease==null?null:lease.toInstant(),r.getString(22),r.getLong(23),r.getString(24),r.getString(25),
                r.getString(26),r.getString(27),r.getString(28));},lane,seq,PlatformStoredCodec.MAX_MANIFEST_BYTES*2);
    }
    private static String checkpointDigest(Checkpoint c){
        var d=new ReceiverProtocol.Digester("eda-v2-stored-target-checkpoint");
        for(String value:new String[]{c.route().laneId(),Long.toString(c.consumed()),Long.toString(c.successfulSequence()),
                Long.toString(c.sourceOrdinal()),c.sourceRevision(),c.sourceRegistrationVersion(),c.sourceDigest(),c.mappingVersion(),
                c.projection()==null?null:c.projection().digest()})d.add(value);
        return d.finish();
    }
    private static Checkpoint previousCheckpoint(Connection db,Route route,long seq,StoredPlan stored)throws SQLException{
        Projection old=stored.priorProjection==null?null:loadProjection(db,route.laneId(),stored.priorProjection);
        Checkpoint prior=new Checkpoint(route,seq-1,stored.priorSuccess,stored.priorOrdinal,stored.priorRevision,
                stored.priorSourceVersion,stored.priorSourceDigest,stored.priorMapping,old);
        check(checkpointDigest(prior).equals(stored.priorCheckpointDigest),"durable previous checkpoint digest mismatch");
        return prior;
    }
    private static Manifest manifest(Connection db,Route route,long seq,StoredPlan stored)throws SQLException{
        check(stored!=null,"durable plan missing");
        Manifest m=PlatformStoredCodec.decodeManifest(unhex(stored.manifestWire,PlatformStoredCodec.MAX_MANIFEST_BYTES));
        Plan p=m.plan();
        check(m.sequence()==seq&&p.route().equals(route)&&stored.source.equals(route.sourceId())&&stored.target.equals(route.targetId())
                &&stored.sourceVersion.equals(p.sourceRegistrationVersion())&&stored.targetVersion.equals(p.targetRegistrationVersion())
                &&stored.mapping.equals(p.mappingVersion())&&p.sourceRevision().equals(stored.ordinal+":"+stored.revision)
                &&stored.sourceDigest.equals(p.sourceSnapshotDigest())&&stored.priorSuccess==p.priorSuccessSequence()
                &&Objects.equals(stored.priorProjection,p.priorProjectionDigest())&&stored.nextProjection.equals(p.nextProjectionDigest())
                &&stored.batch.equals(m.batchId())&&stored.planDigest.equals(p.digest())&&stored.manifestDigest.equals(m.digest())
                &&stored.batchCount==m.batches().size(),"frozen plan/manifest drift");
        registrations(db,p);
        String lane=route.laneId();
        Checkpoint previous=previousCheckpoint(db,route,seq,stored);
        Projection before=previous.projection()==null?Projection.empty():previous.projection();
        Projection after=loadProjection(db,lane,p.nextProjectionDigest());
        verifyTransform(m,before,after);
        check(count(db,"SELECT COUNT(*) FROM eda_v2_batch WHERE lane_id=? AND candidate_sequence=?",lane,seq)==m.batches().size(),
                "durable batch count mismatch");
        long events=m.batches().stream().mapToLong(b->b.events().size()).sum();
        check(count(db,"SELECT COUNT(*) FROM eda_v2_event WHERE lane_id=? AND candidate_sequence=?",lane,seq)==events,"durable event count");
        long expectedBatchHex=m.batches().stream().mapToLong(b->2L*PlatformStoredCodec.encodeBatch(b).length).sum();
        long expectedEventHex=m.batches().stream().flatMap(b->b.events().stream()).mapToLong(e->e.after()==null?0:2L*e.after().size()).sum();
        check(count(db,"SELECT COALESCE(SUM(octet_length(batch_wire_hex)),0) FROM eda_v2_batch WHERE lane_id=? AND candidate_sequence=?",lane,seq)==expectedBatchHex
                &&count(db,"SELECT COALESCE(SUM(octet_length(payload_wire_hex)),0) FROM eda_v2_event WHERE lane_id=? AND candidate_sequence=?",lane,seq)==expectedEventHex,
                "durable redundant batch/event byte drift");
        try(var q=stmt(db,"""
                SELECT batch_ordinal,batch_digest,batch_wire_hex,payload_bytes FROM eda_v2_batch
                WHERE lane_id=? AND candidate_sequence=? AND octet_length(batch_wire_hex)<=? ORDER BY batch_ordinal LIMIT 65
                """,lane,seq,PlatformStoredCodec.MAX_BATCH_BYTES*2);var rs=q.executeQuery();
            var eq=stmt(db,"""
                SELECT batch_ordinal,event_ordinal,event_id,logical_key_digest,event_digest,operation,before_digest,after_digest,payload_wire_hex
                FROM eda_v2_event WHERE lane_id=? AND candidate_sequence=? AND
                (payload_wire_hex IS NULL OR octet_length(payload_wire_hex)<=524288)
                ORDER BY batch_ordinal,event_ordinal LIMIT 2001
                """,lane,seq);var er=eq.executeQuery()){
            for(Batch b:m.batches()){
                long bytes=b.events().stream().mapToLong(e->e.after()==null?0:e.after().size()).sum();
                check(rs.next()&&rs.getInt(1)==b.ordinal()&&rs.getString(2).equals(b.digest())
                        &&rs.getString(3).equals(hex(PlatformStoredCodec.encodeBatch(b)))&&rs.getLong(4)==bytes,"durable batch drift");
                int ordinal=0;
                for(Event e:b.events()){
                    check(er.next()&&er.getInt(1)==b.ordinal()&&er.getInt(2)==ordinal++&&er.getString(3).equals(e.id())
                            &&er.getString(4).equals(e.key().identity())&&er.getString(5).equals(e.digest())
                            &&er.getString(6).equals(e.operation().name())&&Objects.equals(er.getString(7),e.beforeDigest())
                            &&Objects.equals(er.getString(8),e.afterDigest())&&Objects.equals(er.getString(9),e.after()==null?null:hex(e.after().bytes())),
                            "durable event drift");
                }
            }
            check(!rs.next()&&!er.next(),"unexpected batch/event row");
        }
        return m;
    }
    /** Verify complete target transformation, not merely internally consistent manifest hashes. */
    public static void verifyTransform(Manifest m,Projection before,Projection after){
        Objects.requireNonNull(m);Objects.requireNonNull(before);Objects.requireNonNull(after);
        check((m.plan().priorProjectionDigest()==null?before.entries().isEmpty():m.plan().priorProjectionDigest().equals(before.digest()))
                        &&m.plan().nextProjectionDigest().equals(after.digest()),"projection lineage digest mismatch");
        var keys=new java.util.HashSet<>(before.entries().keySet());keys.addAll(after.entries().keySet());
        var changed=new java.util.HashSet<String>();
        for(String k:keys){
            Entry b=before.entries().get(k),a=after.entries().get(k);
            if(b!=null&&a!=null){
                check(b.key().equals(a.key()),"logical key digest collision");
                if(b.payload().equals(a.payload()))continue;
            }
            changed.add(k);
        }
        for(Batch batch:m.batches())for(Event e:batch.events()){
            String k=e.key().identity();
            check(changed.remove(k),"manifest extra/duplicate logical key");
            Entry b=before.entries().get(k),a=after.entries().get(k);
            Operation op=b==null?Operation.CREATE:a==null?Operation.DELETE:Operation.UPDATE;
            check(e.key().equals(a==null?b.key():a.key())&&e.operation()==op
                    &&Objects.equals(e.beforeDigest(),b==null?null:b.payload().digest())
                    &&Objects.equals(e.after(),a==null?null:a.payload()),"manifest event differs from projection transformation");
        }
        check(changed.isEmpty(),"manifest omitted changed logical key");
    }
    private static void retainedBudget(Connection db,String lane,Manifest m,Projection next)throws SQLException{
        long chars=0;
        for(String sql:new String[]{
                "SELECT COALESCE(SUM(octet_length(projection_wire_hex)),0) FROM eda_v2_projection WHERE lane_id=?",
                "SELECT COALESCE(SUM(octet_length(key_wire_hex)+octet_length(payload_wire_hex)),0) FROM eda_v2_projection_entry WHERE lane_id=?",
                "SELECT COALESCE(SUM(octet_length(manifest_wire_hex)),0) FROM eda_v2_plan WHERE lane_id=?",
                "SELECT COALESCE(SUM(octet_length(batch_wire_hex)),0) FROM eda_v2_batch WHERE lane_id=?",
                "SELECT COALESCE(SUM(octet_length(payload_wire_hex)),0) FROM eda_v2_event WHERE lane_id=?"}){
            chars=Math.addExact(chars,count(db,sql,lane));check(chars<=MAX_RETAINED_HEX_CHARS,"retained lane bytes cap");
        }
        chars=Math.addExact(chars,PlatformStoredCodec.encodeManifest(m).length*2L);
        for(Batch b:m.batches()){
            chars=Math.addExact(chars,PlatformStoredCodec.encodeBatch(b).length*2L);
            for(Event e:b.events())if(e.after()!=null)chars=Math.addExact(chars,e.after().size()*2L);
        }
        if(projectionRow(db,lane,next.digest())==null){
            chars=Math.addExact(chars,PlatformStoredCodec.encodeProjection(next).length*2L);
            for(Entry e:next.entries().values())chars=Math.addExact(chars,2L*(PlatformStoredCodec.encodeKey(e.key()).length+e.payload().size()));
        }
        check(chars<=MAX_RETAINED_HEX_CHARS,"retained lane encoded payload cap; explicit maintenance required");
    }
    /**
     * Freeze exact immutable payload/projection rows. Requires a trusted server-side
     * Catalog-created FrozenRun and previously provisioned/validated registrations.
     */
    public void freeze(FrozenRun run,String serviceRunId){
        Objects.requireNonNull(run);label(serviceRunId);
        Manifest m=run.manifest();Plan p=m.plan();String lane=p.route().laneId();long seq=m.sequence();
        tx(db->{
            Route route=route(db,lane);check(route.equals(p.route()),"frozen route mismatch");
            Cp c=checkpoint(db,route);
            StoredPlan stored=storedPlan(db,lane,seq);
            if(stored!=null){
                check(stored.runId.equals(serviceRunId)&&stored.principal.equals(run.initiatingPrincipal())
                                &&manifest(db,route,seq,stored).equals(m)&&stored.ordinal==run.sourceOrdinal()
                                &&stored.revision.equals(run.sourceRevision())&&stored.sourceDigest.equals(run.sourceDigest())
                                &&stored.priorCheckpointDigest.equals(checkpointDigest(run.prior())),
                        "conflicting immutable freeze");
                return null;
            }
            match(c,run.prior(),route);check(seq==Math.addExact(c.consumed,1),"freeze sequence not next");
            registrations(db,p);
            check(count(db,"SELECT COUNT(*) FROM eda_v2_plan WHERE lane_id=?",lane)<MAX_PLANS,"reference plan retention cap");
            Projection previous=c.projection==null?Projection.empty():loadProjection(db,lane,c.projection);
            if(c.projection!=null)check(previous.digest().equals(run.prior().projection().digest()),"prior projection drift");
            verifyTransform(m,previous,run.next());
            retainedBudget(db,lane,m,run.next());
            saveProjection(db,lane,run.next());
            exactly(update(db,"""
                    INSERT INTO eda_v2_plan(lane_id,candidate_sequence,service_run_id,initiating_principal,source_id,target_id,
                    source_registration_version,target_registration_version,mapping_version,source_ordinal,source_revision,source_digest,
                    prior_successful_sequence,prior_projection_digest,next_projection_digest,batch_id,plan_digest,manifest_digest,
                    manifest_wire_hex,batch_count,current_epoch,owner_id,lease_until,state,prior_source_ordinal,prior_source_revision,
                    prior_source_registration_version,prior_source_digest,prior_mapping_version,prior_checkpoint_digest)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL,NULL,'FROZEN',?,?,?,?,?,?)
                    """,lane,seq,serviceRunId,run.initiatingPrincipal(),route.sourceId(),route.targetId(),
                    p.sourceRegistrationVersion(),p.targetRegistrationVersion(),p.mappingVersion(),run.sourceOrdinal(),run.sourceRevision(),run.sourceDigest(),
                    p.priorSuccessSequence(),p.priorProjectionDigest(),p.nextProjectionDigest(),m.batchId(),p.digest(),m.digest(),
                    hex(PlatformStoredCodec.encodeManifest(m)),m.batches().size(),c.epoch,
                    run.prior().successfulSequence()==0?null:run.prior().sourceOrdinal(),run.prior().sourceRevision(),
                    run.prior().sourceRegistrationVersion(),run.prior().sourceDigest(),run.prior().mappingVersion(),checkpointDigest(run.prior())));
            for(Batch b:m.batches()){
                long bytes=b.events().stream().mapToLong(e->e.after()==null?0:e.after().size()).sum();
                exactly(update(db,"INSERT INTO eda_v2_batch VALUES (?,?,?,?,?,?)",lane,seq,b.ordinal(),b.digest(),
                        hex(PlatformStoredCodec.encodeBatch(b)),bytes));
                int n=0;
                for(Event e:b.events())exactly(update(db,"INSERT INTO eda_v2_event VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                        lane,seq,b.ordinal(),n++,e.id(),e.key().identity(),e.digest(),e.operation().name(),e.beforeDigest(),
                        e.afterDigest(),e.after()==null?null:hex(e.after().bytes())));
            }
            return null;
        });
    }

    public record Lease(String laneId,long sequence,long epoch,String owner,Manifest manifest,Instant expiresAt){}
    private static boolean pending(StoredPlan p){
        return "FROZEN".equals(p.state)||"DELIVERING".equals(p.state)||"RETRY_REQUIRED".equals(p.state);
    }
    private static void current(Cp c,StoredPlan p,Lease lease,Instant now){
        check(p!=null&&"DELIVERING".equals(p.state)&&lease.sequence==Math.addExact(c.consumed,1)&&c.epoch==lease.epoch&&p.epoch==lease.epoch
                &&Objects.equals(p.owner,lease.owner)&&p.lease!=null&&now.isBefore(p.lease),"stale or expired durable lease");
    }
    public Lease acquire(String lane,long seq,Duration leaseTtl){
        long seconds=ttl(leaseTtl);
        return tx(db->{
            Route route=route(db,lane);Cp c=checkpoint(db,route);StoredPlan p=storedPlan(db,lane,seq);
            Manifest m=manifest(db,route,seq,p);
            Instant now=wallClock(db);
            match(c,previousCheckpoint(db,route,seq,p),route);
            check(pending(p)&&p.epoch==c.epoch&&seq==Math.addExact(c.consumed,1)&&p.priorSuccess==c.success
                    &&Objects.equals(p.priorProjection,c.projection)&&(p.owner==null||p.lease!=null&&!now.isBefore(p.lease)),"pending lease unavailable");
            long epoch=Math.addExact(c.epoch,1);String owner=UUID.randomUUID().toString();Instant until=now.plusSeconds(seconds);
            exactly(update(db,"UPDATE eda_v2_checkpoint SET last_epoch=?,cas_version=? WHERE lane_id=? AND cas_version=?",
                    epoch,Math.addExact(c.cas,1),lane,c.cas));
            exactly(update(db,"UPDATE eda_v2_plan SET current_epoch=?,owner_id=?,lease_until=?,state='DELIVERING' WHERE lane_id=? AND candidate_sequence=? AND current_epoch=?",
                    epoch,owner,until,lane,seq,p.epoch));
            return new Lease(lane,seq,epoch,owner,m,until);
        });
    }
    public Lease heartbeat(Lease lease,Duration leaseTtl){
        long seconds=ttl(leaseTtl);
        return tx(db->{
            Route route=route(db,lease.laneId);Cp c=checkpoint(db,route);StoredPlan p=storedPlan(db,lease.laneId,lease.sequence);
            Manifest m=manifest(db,route,lease.sequence,p);
            check(m.equals(lease.manifest),"lease manifest drift");
            Instant now=wallClock(db);current(c,p,lease,now);Instant until=now.plusSeconds(seconds);
            exactly(update(db,"UPDATE eda_v2_plan SET lease_until=? WHERE lane_id=? AND candidate_sequence=? AND current_epoch=? AND owner_id=? AND lease_until>clock_timestamp()",
                    until,lease.laneId,lease.sequence,lease.epoch,lease.owner));
            return new Lease(lease.laneId,lease.sequence,lease.epoch,lease.owner,m,until);
        });
    }
    public void release(Lease lease){
        tx(db->{
            Route route=route(db,lease.laneId);Cp c=checkpoint(db,route);StoredPlan p=storedPlan(db,lease.laneId,lease.sequence);
            check(manifest(db,route,lease.sequence,p).equals(lease.manifest),"lease manifest drift");current(c,p,lease,wallClock(db));
            exactly(update(db,"UPDATE eda_v2_plan SET owner_id=NULL,lease_until=NULL,state='RETRY_REQUIRED' WHERE lane_id=? AND candidate_sequence=? AND current_epoch=? AND owner_id=? AND lease_until>clock_timestamp()",
                    lease.laneId,lease.sequence,lease.epoch,lease.owner));return null;
        });
    }
    /** Reload verified staged manifest. Restoring original registered history/authentication is NOT implemented here. */
    public Manifest loadManifest(String lane,long seq){
        return tx(db->{Route route=route(db,lane);checkpoint(db,route);return manifest(db,route,seq,storedPlan(db,lane,seq));});
    }
    /** Private materialization of exact verified durable rows, never assembled from client DTOs. */
    public static final class VerifiedFrozen {
        private final JdbcPlatformLedger origin;
        private final Manifest manifest;
        private final Checkpoint prior;
        private final Projection next;
        private final String principal,runId,sourceRevision,sourceVersion,sourceDigest;
        private final long sourceOrdinal;
        private final TerminalEvidence terminal;
        private VerifiedFrozen(JdbcPlatformLedger origin,Manifest manifest,Checkpoint prior,Projection next,
                               StoredPlan stored,TerminalEvidence terminal){
            this.origin=origin;this.manifest=manifest;this.prior=prior;this.next=next;this.principal=stored.principal;
            this.runId=stored.runId;this.sourceOrdinal=stored.ordinal;this.sourceRevision=stored.revision;
            this.sourceVersion=stored.sourceVersion;this.sourceDigest=stored.sourceDigest;this.terminal=terminal;
        }
        boolean belongsTo(JdbcPlatformLedger expected){return origin==expected;}
        public Manifest manifest(){return manifest;}
        public Checkpoint prior(){return prior;}
        public Projection next(){return next;}
        public String principal(){return principal;}
        public String runId(){return runId;}
        public long sourceOrdinal(){return sourceOrdinal;}
        public String sourceRevision(){return sourceRevision;}
        public String sourceVersion(){return sourceVersion;}
        public String sourceDigest(){return sourceDigest;}
        public java.util.Optional<TerminalEvidence> terminal(){return java.util.Optional.ofNullable(terminal);}
    }
    /** Trusted service caller must authorize selection BEFORE looking up lane or sequence. */
    public VerifiedFrozen loadFrozen(Route authorizedRoute,long seq){
        return tx(db->{
            Route route=route(db,authorizedRoute.laneId());check(route.equals(authorizedRoute),"authorized route mismatch");
            Cp c=checkpoint(db,route);StoredPlan p=storedPlan(db,route.laneId(),seq);
            Manifest m=manifest(db,route,seq,p);
            Checkpoint previous=previousCheckpoint(db,route,seq,p);
            Projection next=loadProjection(db,route.laneId(),p.nextProjection);
            TerminalEvidence t=terminal(db,route.laneId(),seq);
            if(t==null){
                check(pending(p)&&p.epoch==c.epoch&&seq==Math.addExact(c.consumed,1),"not exact pending successor");
                match(c,previous,route);
            }else{
                t.verifyExact(new Claim(m,p.epoch));
                check(p.state.equals(t.kind()==TerminalKind.FINISHED?"CONFIRMED":"ABORT_CONFIRMED")&&p.owner==null&&p.lease==null&&c.consumed>=seq,
                        "durable terminal/plan state mismatch");
                if(c.consumed==seq){
                    Checkpoint expected=t.kind()==TerminalKind.FINISHED?
                            new Checkpoint(route,seq,seq,p.ordinal,p.revision,p.sourceVersion,p.sourceDigest,p.mapping,next):
                            new Checkpoint(route,seq,previous.successfulSequence(),previous.sourceOrdinal(),previous.sourceRevision(),
                                    previous.sourceRegistrationVersion(),previous.sourceDigest(),previous.mappingVersion(),previous.projection());
                    match(c,expected,route);
                }
            }
            return new VerifiedFrozen(this,m,previous,next,p,t);
        });
    }
    public Checkpoint loadCheckpoint(Route authorizedRoute){
        return tx(db->{
            Route route=route(db,authorizedRoute.laneId());check(route.equals(authorizedRoute),"authorized route mismatch");
            Cp c=checkpoint(db,route);
            Projection projection=c.projection==null?null:loadProjection(db,route.laneId(),c.projection);
            return new Checkpoint(route,c.consumed,c.success,c.ordinal,c.revision,c.sourceVersion,c.sourceDigest,c.mapping,projection);
        });
    }
    public enum Result { CONFIRMED,ALREADY_CONFIRMED }
    private static TerminalEvidence terminal(Connection db,String lane,long seq)throws SQLException{
        return optional(db,"""
                SELECT lane_id,plan_digest,candidate_sequence,batch_id,receiver_epoch,manifest_digest,terminal_kind,
                    committed_successful_sequence,committed_projection_digest,receipt_id
                    FROM eda_v2_terminal_receipt WHERE lane_id=? AND candidate_sequence=?
                """,r->new TerminalEvidence(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),r.getLong(5),r.getString(6),
                TerminalKind.valueOf(r.getString(7)),r.getLong(8),r.getString(9),r.getString(10)),lane,seq);
    }
    /** Current-process Catalog-created exact terminal evidence only; actual receiver auth is configured transport's responsibility. */
    public Result confirm(Lease lease,Confirmation confirmation){
        Objects.requireNonNull(confirmation);
        return tx(db->{
            Route route=route(db,lease.laneId);Cp c=checkpoint(db,route);StoredPlan p=storedPlan(db,lease.laneId,lease.sequence);
            Manifest m=manifest(db,route,lease.sequence,p);
            check(m.equals(lease.manifest),"confirmation manifest drift");
            TerminalEvidence receipt=confirmation.receipt();
            receipt.verifyExact(new Claim(m,lease.epoch));
            String state=receipt.kind()==TerminalKind.FINISHED?"CONFIRMED":"ABORT_CONFIRMED";
            TerminalEvidence prior=terminal(db,lease.laneId,lease.sequence);
            if(prior!=null){
                check(prior.equals(receipt)&&state.equals(p.state)&&c.consumed>=lease.sequence,"conflicting immutable terminal");
                if(c.consumed==lease.sequence)match(c,confirmation.after(),route);
                return Result.ALREADY_CONFIRMED;
            }
            current(c,p,lease,wallClock(db));
            Checkpoint before=confirmation.before(),after=confirmation.after();
            match(c,before,route);
            check(before.sameState(previousCheckpoint(db,route,lease.sequence,p)),"stored prior checkpoint differs");
            check(p.priorSuccess==before.successfulSequence()&&Objects.equals(p.priorProjection,c.projection)
                    &&after.route().equals(route)&&after.consumed()==lease.sequence&&after.successfulSequence()==receipt.committedSuccessSequence()
                    &&Objects.equals(after.projection()==null?null:after.projection().digest(),receipt.committedProjectionDigest()),"confirmation checkpoint lineage");
            if(receipt.kind()==TerminalKind.FINISHED){
                check(after.successfulSequence()==lease.sequence&&p.ordinal==after.sourceOrdinal()&&p.revision.equals(after.sourceRevision())
                        &&p.sourceVersion.equals(after.sourceRegistrationVersion())&&p.sourceDigest.equals(after.sourceDigest())
                        &&p.mapping.equals(after.mappingVersion())&&p.nextProjection.equals(after.projection().digest()),"success projection metadata mismatch");
            }else{
                check(after.successfulSequence()==before.successfulSequence()&&after.sourceOrdinal()==before.sourceOrdinal()
                        &&Objects.equals(after.sourceRevision(),before.sourceRevision())&&Objects.equals(after.sourceRegistrationVersion(),before.sourceRegistrationVersion())
                        &&Objects.equals(after.sourceDigest(),before.sourceDigest())&&Objects.equals(after.mappingVersion(),before.mappingVersion())
                        &&Objects.equals(receipt.committedProjectionDigest(),c.projection),"abort changed target baseline");
            }
            exactly(update(db,"INSERT INTO eda_v2_terminal_receipt VALUES (?,?,?,?,?,?,?,?,?,?)",lease.laneId,lease.sequence,
                    receipt.batchId(),receipt.planDigest(),receipt.manifestDigest(),receipt.receiverEpoch(),receipt.kind().name(),
                    receipt.committedSuccessSequence(),receipt.committedProjectionDigest(),receipt.receiptId()));
            exactly(update(db,"""
                    UPDATE eda_v2_checkpoint SET consumed_sequence=?,successful_sequence=?,successful_source_ordinal=?,successful_source_revision=?,
                    successful_source_registration_version=?,successful_source_digest=?,successful_mapping_version=?,successful_projection_digest=?,
                    cas_version=? WHERE lane_id=? AND cas_version=? AND consumed_sequence=? AND last_epoch=?
                    """,after.consumed(),after.successfulSequence(),after.successfulSequence()==0?null:after.sourceOrdinal(),
                    after.sourceRevision(),after.sourceRegistrationVersion(),after.sourceDigest(),after.mappingVersion(),
                    after.projection()==null?null:after.projection().digest(),Math.addExact(c.cas,1),lease.laneId,c.cas,c.consumed,lease.epoch));
            exactly(update(db,"UPDATE eda_v2_plan SET state=?,owner_id=NULL,lease_until=NULL WHERE lane_id=? AND candidate_sequence=? AND current_epoch=? AND owner_id=? AND lease_until>clock_timestamp()",
                    state,lease.laneId,lease.sequence,lease.epoch,lease.owner));
            return Result.CONFIRMED;
        });
    }
}
