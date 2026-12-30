package com.eda.service;

import com.eda.delivery.protocol.JdbcFixtureReceiver;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.model.ExternalChange;
import com.eda.domain.model.ExtractionRequest;
import com.eda.persistence.ChangeRepository;
import com.eda.exception.ConcurrentExtractionException;
import com.eda.exception.EdaException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Durable offline fixture coordinator. Does not enable a production source or receiver. */
@Service
public class FixtureDeliveryCoordinator {
    private static final Duration LEASE = Duration.ofMinutes(5);
    Duration renewalInterval() { return LEASE.dividedBy(5); }

    private static final String TARGET="offline-fixture-v1";
    private final JdbcTemplate jdbc;
    private final ChangeRepository changeRepo;
    private static final int MAX_MANIFEST_BATCHES=100_000;
    private final ObjectMapper json = new ObjectMapper()
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY,true)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final JdbcLaneCoordinator lanes;
    private final JdbcFixtureReceiver receiver;
    private final org.springframework.transaction.support.TransactionTemplate transactions;

    public FixtureDeliveryCoordinator(JdbcTemplate jdbc,PlatformTransactionManager tm,ChangeRepository changeRepo) {
        this.jdbc=jdbc;
        this.changeRepo=changeRepo;
        this.transactions=new org.springframework.transaction.support.TransactionTemplate(tm);
        this.lanes=new JdbcLaneCoordinator(jdbc,tm,Clock.systemUTC(),LEASE);
        this.receiver=new JdbcFixtureReceiver(jdbc,tm);
    }

    public record Plan(long runId,String requestId,ExtractionRequest request,String digest) {}

    /** Call before opening the acceptance transaction so concurrent registration never needs a second connection. */
    public void prepareLane(ExtractionRequest request) {
        lanes.initialize(new JdbcLaneCoordinator.LaneKey(request.dataSourceId(),request.scope().scopeKey(),TARGET),1L);
    }

    /** Joins the run INSERT transaction. Carries exact dropBundleRef across service restart. */
    public void register(long runId,ExtractionRequest request) {
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            prepareLane(request);
        }
        transactions.executeWithoutResult(status->registerInTransaction(runId,request));
    }

    private void registerInTransaction(long runId,ExtractionRequest request) {
        try {
            String raw=json.writeValueAsString(request);
            var hash=new ReceiverProtocol.Digester("eda-fixture-plan-v1");
            hash.add(TARGET); hash.add("1"); hash.add(raw);
            var lane=new JdbcLaneCoordinator.LaneKey(request.dataSourceId(),request.scope().scopeKey(),TARGET);
            long ordinal=lanes.nextAcceptanceOrder(lane);
            jdbc.update("""
                    INSERT INTO eda_fixture_plan(run_id,request_id,request_json,plan_digest,lane_id,accepted_order,bundle_ref)
                    VALUES(?,?,?,?,?,?,?)
                    """,runId,UUID.randomUUID().toString(),raw,hash.finish(),lane.id(),ordinal,request.dropBundleRef());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new EdaException("cannot persist fixture extraction plan",e);
        }
    }

    /** Atomic scoped request idempotency. Client key is never a service-generated request ID. */
    public long acceptIdempotent(ExtractionRequest request,String principal,String operation,String clientKey,
                                 java.util.function.LongSupplier create) {
        if(principal==null||principal.isBlank()||principal.length()>128
                ||operation==null||operation.isBlank()||operation.length()>64
                ||clientKey==null||clientKey.isBlank()||clientKey.length()>128
                ||clientKey.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("invalid idempotency identity");
        }
        String jsonBody;
        try{jsonBody=json.writeValueAsString(request);}
        catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new EdaException("cannot encode request",e);}
        var kd=new ReceiverProtocol.Digester("eda-client-key-v1");kd.add(clientKey);
        String keyDigest=kd.finish();
        var bd=new ReceiverProtocol.Digester("eda-idempotent-request-v1");bd.add(jsonBody);
        String bodyDigest=bd.finish();
        var lane=new JdbcLaneCoordinator.LaneKey(request.dataSourceId(),request.scope().scopeKey(),TARGET);
        prepareLane(request);
        return transactions.execute(status->{
            lanes.lockAcceptance(lane);
            record Existing(long runId,String digest){}
            var prior=jdbc.query("""
                    SELECT run_id,request_digest FROM eda_request_idempotency WHERE principal_id=?
                    AND operation=? AND lane_id=? AND client_key_digest=?
                    """,(rs,n)->new Existing(rs.getLong(1),rs.getString(2)),
                    principal,operation,lane.id(),keyDigest);
            if(!prior.isEmpty()){
                if(!prior.get(0).digest().equals(bodyDigest))throw new ConcurrentExtractionException("idempotency key request differs");
                return prior.get(0).runId();
            }
            long runId=create.getAsLong(); // insert run and register exact plan within this transaction
            Plan plan=load(runId);
            jdbc.update("""
                    INSERT INTO eda_request_idempotency(principal_id,operation,lane_id,client_key_digest,
                      request_digest,service_request_id,run_id) VALUES(?,?,?,?,?,?,?)
                    """,principal,operation,lane.id(),keyDigest,bodyDigest,plan.requestId(),runId);
            return runId;
        });
    }

    public Plan load(long runId) {
        var rows=jdbc.query("""
                SELECT p.request_id,p.request_json,p.plan_digest,r.data_source_id,r.scope_key,r.trigger_type,r.extraction_type,p.lane_id,p.accepted_order
                  FROM eda_fixture_plan p JOIN extraction_run r ON p.run_id=r.id WHERE p.run_id=?
                """,(rs,n)->{
            try {
                String raw=rs.getString(2);
                var hash=new ReceiverProtocol.Digester("eda-fixture-plan-v1");
                hash.add(TARGET);hash.add("1");hash.add(raw);
                if(!hash.finish().equals(rs.getString(3))) throw new EdaException("frozen plan digest mismatch");
                ExtractionRequest request=json.readValue(raw,ExtractionRequest.class);
                if(!request.dataSourceId().equals(rs.getString(4)) || !request.scope().scopeKey().equals(rs.getString(5))
                        || !request.triggerType().name().equals(rs.getString(6))
                        || !(request.type().name().equals(rs.getString(7))
                             || request.type()==com.eda.domain.enums.ExtractionType.INCREMENTAL && "FULL".equals(rs.getString(7)))) {
                    throw new EdaException("frozen plan differs from persisted run");
                }
                var expectedLane=new JdbcLaneCoordinator.LaneKey(request.dataSourceId(),request.scope().scopeKey(),TARGET);
                if(!expectedLane.id().equals(rs.getString(8)) || rs.getObject(9,Long.class)==null)
                    throw new EdaException("frozen plan lane/order missing; migration required");
                return new Plan(runId,rs.getString(1),request,rs.getString(3));
            } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                throw new EdaException("persisted fixture plan is unreadable",ex);
            }
        },runId);
        return rows.stream().findFirst().orElseThrow(()->new EdaException("missing frozen plan; explicit migration required"));
    }

    /** Target ownership is proven by valid persisted plan+lane, not a constant assumed for old rows. */
    public java.util.Optional<String> targetOf(long runId) {
        try {
            Plan plan=load(runId);
            var row=jdbc.query("""
                    SELECT l.target_id,l.source_id,l.scope_key FROM eda_fixture_plan p
                    JOIN eda_lane_state l ON l.lane_id=p.lane_id WHERE p.run_id=?
                    """,(rs,n)->java.util.List.of(rs.getString(1),rs.getString(2),rs.getString(3)),runId);
            return row.stream().filter(values->TARGET.equals(values.get(0)) && values.get(1).equals(plan.request().dataSourceId())
                    && values.get(2).equals(plan.request().scope().scopeKey())).map(values->values.get(0)).findFirst();
        } catch (RuntimeException invalid) {
            return java.util.Optional.empty();
        }
    }

    public boolean ownsBundle(String ref,String source,String scope,String target) {
        var ids=jdbc.queryForList("""
                SELECT p.run_id FROM eda_fixture_plan p JOIN eda_lane_state l ON l.lane_id=p.lane_id
                WHERE p.bundle_ref=? AND l.source_id=? AND l.scope_key=? AND l.target_id=?
                """,Long.class,ref,source,scope,target);
        return ids.stream().anyMatch(id->targetOf(id).filter(target::equals).isPresent()
                && ref.equals(load(id).request().dropBundleRef()));
    }

    public List<Long> requested(int limit) {
        int n=Math.min(Math.max(limit,1),100);
        return jdbc.queryForList("""
                SELECT p.run_id FROM eda_fixture_plan p JOIN extraction_run r ON p.run_id=r.id
                JOIN eda_lane_state l ON l.lane_id=p.lane_id
                WHERE r.status IN ('REQUESTED','EXTRACTING','SNAPSHOT_READY','DIFFING','DELIVERING')
                    AND (l.owner_token IS NULL OR l.lease_until<=CURRENT_TIMESTAMP)
                    AND (l.pending_run_id=p.run_id OR (
                        l.pending_run_id IS NULL AND NOT EXISTS (
                            SELECT 1 FROM eda_fixture_plan prior_plan
                            JOIN extraction_run prior_run ON prior_run.id=prior_plan.run_id
                            WHERE prior_plan.lane_id=p.lane_id
                              AND prior_plan.accepted_order<p.accepted_order
                              AND prior_run.status NOT IN ('SUCCEEDED','CANCELLED')
                        )
                    ))
                ORDER BY p.run_id LIMIT ?
                """,Long.class,n);
    }

    public JdbcLaneCoordinator.Attempt claim(Plan p) {
        var key=new JdbcLaneCoordinator.LaneKey(p.request().dataSourceId(),p.request().scope().scopeKey(),TARGET);
        lanes.initialize(key,1L);
        return lanes.claim(key,1L,p.runId(),p.digest(),UUID.randomUUID().toString());
    }

    public JdbcLaneCoordinator.Pending pending(JdbcLaneCoordinator.Attempt a) {
        return lanes.state(a.lane()).pending();
    }

    public void heartbeat(JdbcLaneCoordinator.Attempt a) {lanes.heartbeat(a);}
    public void release(JdbcLaneCoordinator.Attempt a) {lanes.releaseAttempt(a);}
    public JdbcLaneCoordinator.Confirmation confirm(JdbcLaneCoordinator.Attempt a,ReceiverProtocol.TerminalReceipt r) {return lanes.confirmTerminal(a,r);}

    /** Fixture batches carry event identity and content digest, not real business data. */
    public ReceiverProtocol.TerminalReceipt deliver(JdbcLaneCoordinator.Attempt a,
              String snapshotId,String previousSnapshotId) {
        List<String> digests=manifestDigests(a);
        String manifest=ReceiverProtocol.manifestDigest(digests);
        ReceiverProtocol.Claim claim=lanes.arm(a,manifest,digests,snapshotId,previousSnapshotId);
        Optional<ReceiverProtocol.TerminalReceipt> terminal=receiver.terminal(a.lane().id(),a.sequence());
        if (terminal.isPresent()) {
            if (terminal.get().kind()!=ReceiverProtocol.TerminalKind.FINISHED
                    || !terminal.get().batchId().equals(a.batchId()) || !terminal.get().digest().equals(manifest)) {
                throw new ConcurrentExtractionException("receiver terminal receipt conflicts with change set");
            }
            return terminal.get();
        }
        heartbeat(a);
        receiver.claim(claim);
        forEachBatch(a,batch->{
            heartbeat(a);
            if(batch.ordinal()>=digests.size()||!digests.get(batch.ordinal()).equals(batch.digest()))
                throw new EdaException("durable change set differs from manifest");
            String receipt=receiver.apply(claim,batch);
            if (!batch.digest().equals(receipt)) throw new EdaException("receiver batch receipt mismatch");
        });
        heartbeat(a);
        return receiver.finish(claim);
    }

    public ReceiverProtocol.TerminalReceipt abort(JdbcLaneCoordinator.Attempt a) {
        var pending=pending(a);
        if (pending==null) throw new ConcurrentExtractionException("pending lane absent");
        Optional<ReceiverProtocol.TerminalReceipt> terminal=receiver.terminal(a.lane().id(),a.sequence());
        if (terminal.isPresent()) {
            if (terminal.get().kind()!=ReceiverProtocol.TerminalKind.ABORTED
                    || !terminal.get().batchId().equals(a.batchId())) {
                throw new ConcurrentExtractionException("receiver already finished; replay to reconcile");
            }
            return terminal.get();
        }
        heartbeat(a);
        if (pending.manifestDigest()==null) return receiver.abortUnclaimed(a.receiverKey(),a.planDigest());
        var digests=manifestDigests(a);
        var claim=lanes.arm(a,ReceiverProtocol.manifestDigest(digests),digests,pending.snapshotId(),pending.previousSnapshotId());
        receiver.claim(claim);
        return receiver.abortClaimed(claim);
    }

    /** A digest manifest is explicitly bounded; no change payload list scales with total change count. */
    private List<String> manifestDigests(JdbcLaneCoordinator.Attempt a) {
        var result=new ArrayList<String>();
        forEachBatch(a,batch->{
            if(result.size()>=MAX_MANIFEST_BATCHES)throw new EdaException("fixture delivery manifest too large");
            result.add(batch.digest());
        });
        return List.copyOf(result);
    }

    public com.eda.diff.ChangeDetector.Stats countChanges(long runId) {
        int phase=-1;long after=0,created=0,updated=0,deleted=0;
        while(true){
            var page=changeRepo.pageByRunId(runId,phase,after,500);
            if(page.isEmpty())break;
            for(var row:page){
                switch(row.change().changeType()){case CREATE->created++;case UPDATE->updated++;case DELETE->deleted++;}
            }
            var last=page.get(page.size()-1);phase=last.phase();after=last.id();
        }
        return new com.eda.diff.ChangeDetector.Stats(created,updated,deleted);
    }

    private void forEachBatch(JdbcLaneCoordinator.Attempt a,java.util.function.Consumer<ReceiverProtocol.Batch> sink) {
        int phase=-1;
        long after=0;
        int batchOrdinal=0;
        long eventOrdinal=0;
        while(true) {
            heartbeat(a);
            var page=changeRepo.pageByRunId(a.runId(),phase,after,500);
            if(page.isEmpty())break;
            var events=new ArrayList<ReceiverProtocol.Event>(page.size());
            for(var row:page){
                ExternalChange change=row.change();
                var payload=new ReceiverProtocol.Digester("eda-fixture-change-v1");
                payload.add(change.subjectType().name());payload.add(change.changeType().name());
                payload.add(change.resourceType());payload.add(change.containerKey());payload.add(change.externalId());
                payload.add(change.targetResourceType());payload.add(change.targetExternalId());payload.add(change.relationType());
                payload.add(change.beforeHash());payload.add(change.afterHash());payload.add(change.payloadRef());
                payload.add(change.targetContainerKey());payload.add(change.relationDirection());payload.add(change.relationId());
                payload.add(change.targetVersion());payload.add(change.targetVisibility());
                String content=payload.finish();
                var id=new ReceiverProtocol.Digester("eda-fixture-event-id-v1");
                id.add(a.batchId());id.add(Long.toString(eventOrdinal++));id.add(content);
                events.add(new ReceiverProtocol.Event(id.finish(),content));
            }
            sink.accept(new ReceiverProtocol.Batch(batchOrdinal++,events));
            var last=page.get(page.size()-1);phase=last.phase();after=last.id();
        }
    }
}
