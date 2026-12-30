package com.eda.service;

import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.exception.ConcurrentExtractionException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** EDA-side pending lane and delivery sequencing ledger. No receiver calls occur inside its DB transactions. */
public final class JdbcLaneCoordinator {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate initializationTx;
    private final Clock clock;
    private final Duration lease;

    public JdbcLaneCoordinator(JdbcTemplate jdbc, PlatformTransactionManager tm, Clock clock, Duration lease) {
        if (lease.isNegative() || lease.isZero()) throw new IllegalArgumentException("lease must be positive");
        this.jdbc=jdbc; this.tx=new TransactionTemplate(tm); this.clock=clock; this.lease=lease;
        this.initializationTx=new TransactionTemplate(tm);
        this.initializationTx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record LaneKey(String sourceId,String scopeKey,String targetId) {
        public LaneKey {
            if (sourceId==null || sourceId.isBlank() || scopeKey==null || scopeKey.isBlank()
                    || targetId==null || targetId.isBlank()) throw new IllegalArgumentException("invalid lane");
        }
        public String id() {
            var d = new ReceiverProtocol.Digester("eda-lane-v1");
            d.add(sourceId); d.add(scopeKey); d.add(targetId);
            return d.finish();
        }
    }

    public record Attempt(LaneKey lane, long runId,long sequence,String batchId,long epoch,
                          String ownerToken,String planDigest) {
        public ReceiverProtocol.Key receiverKey() {
            return new ReceiverProtocol.Key(lane.id(),sequence,batchId,epoch);
        }
    }

    public record Pending(long runId,long sequence,String batchId,long epoch,String planDigest,
                          String manifestDigest,Integer expectedBatches,String snapshotId,String previousSnapshotId,
                          String ownerToken,Instant leaseUntil) {}

    public record State(long consumedSequence,long committedBaselineSequence,Long activeGeneration,Pending pending) {}
    public enum Confirmation { NEWLY_CONFIRMED, ALREADY_CONFIRMED }

    private record Locked(State state) {}

    /** Initialize outside any calling transaction, so uniqueness collisions do not poison it. */
    public void initialize(LaneKey lane,long generation) {
        if (generation<1) throw new IllegalArgumentException("invalid generation");
        try {
            initializationTx.executeWithoutResult(status -> jdbc.update("""
                    INSERT INTO eda_lane_state
                    (lane_id,source_id,scope_key,target_id,active_generation,last_consumed_sequence,
                     last_baseline_sequence,epoch)
                    VALUES (?,?,?,?,?,0,0,0)
                    """,lane.id(),lane.sourceId(),lane.scopeKey(),lane.targetId(),generation));
        } catch (DuplicateKeyException existing) {
            // Already initialized. The locked claim verifies the generation and original key.
        }
    }

    /** Joins caller acceptance transaction; serializes idempotency lookup and durable enqueue. */
    public void lockAcceptance(LaneKey lane) {tx.executeWithoutResult(status->lock(lane));}

    /** Must join run/plan acceptance transaction. Serializes the durable FIFO order per lane. */
    public long nextAcceptanceOrder(LaneKey lane) {
        return tx.execute(status->{
            lock(lane);
            Long previous=jdbc.queryForObject("SELECT last_accepted_order FROM eda_lane_state WHERE lane_id=?",Long.class,lane.id());
            long next=Math.addExact(previous==null?0L:previous,1L);
            jdbc.update("UPDATE eda_lane_state SET last_accepted_order=? WHERE lane_id=?",next,lane.id());
            return next;
        });
    }

    public Attempt claim(LaneKey lane,long generation,long runId,String frozenPlanDigest,String ownerToken) {
        ReceiverProtocol.requireDigest(frozenPlanDigest);
        if (ownerToken==null || ownerToken.isBlank() || runId<1) throw new IllegalArgumentException("invalid owner");
        try {
            return tx.execute(status -> {
            State state=lock(lane).state();
            if (state.activeGeneration()!=generation) conflict("lane generation changed");
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT CASE WHEN COUNT(*)>0 THEN TRUE ELSE FALSE END FROM eda_delivery_terminal WHERE run_id=?",Boolean.class,runId))) {
                conflict("run already has terminal delivery receipt");
            }
            List<String> bindings=jdbc.queryForList("SELECT lane_id FROM eda_lane_run_binding WHERE run_id=?",String.class,runId);
            if (bindings.isEmpty()) {
                jdbc.update("INSERT INTO eda_lane_run_binding(run_id,lane_id) VALUES(?,?)",runId,lane.id());
            } else if (!bindings.get(0).equals(lane.id())) {
                conflict("run is bound to another lane");
            }
            Pending p=state.pending();
            if(p==null){
                List<Long> earliest=jdbc.queryForList("""
                    SELECT p.run_id FROM eda_fixture_plan p JOIN extraction_run r ON r.id=p.run_id
                     WHERE p.lane_id=? AND p.accepted_order IS NOT NULL
                       AND r.status NOT IN ('SUCCEEDED','CANCELLED')
                     ORDER BY p.accepted_order LIMIT 1
                    """,Long.class,lane.id());
                if(!earliest.isEmpty() && earliest.get(0)!=runId)conflict("earlier accepted run remains unfinished");
            }
            if (p!=null) {
                if (p.runId()!=runId || !p.planDigest().equals(frozenPlanDigest)) {
                    conflict("earlier logical batch remains pending");
                }
                if (p.ownerToken()!=null && p.leaseUntil()!=null && p.leaseUntil().isAfter(clock.instant())) {
                    conflict("lane attempt is already active");
                }
            }
            long sequence=p==null?state.consumedSequence()+1:p.sequence();
            String batch=p==null?UUID.randomUUID().toString():p.batchId();
            Long oldEpoch=jdbc.queryForObject("SELECT epoch FROM eda_lane_state WHERE lane_id=?",Long.class,lane.id());
            long epoch=Math.addExact(oldEpoch==null?0L:oldEpoch,1);
            jdbc.update("""
                    UPDATE eda_lane_state SET pending_run_id=?,pending_sequence=?,pending_batch_id=?,
                        plan_digest=?,epoch=?,owner_token=?,lease_until=? WHERE lane_id=?
                    """,runId,sequence,batch,frozenPlanDigest,epoch,ownerToken,expiry(),lane.id());
            return new Attempt(lane,runId,sequence,batch,epoch,ownerToken,frozenPlanDigest);
            });
        } catch (DuplicateKeyException concurrentBinding) {
            throw new ConcurrentExtractionException("run lane binding conflict");
        }
    }

    /** Reclaim with the same pending logical batch only after release or expiry; never skip a sequence. */
    public void heartbeat(Attempt a) {
        tx.executeWithoutResult(status -> {
            requireOwner(lock(a.lane()).state(),a);
            jdbc.update("UPDATE eda_lane_state SET lease_until=? WHERE lane_id=?",expiry(),a.lane().id());
        });
    }

    /** Freeze READY_DIFF input and manifest before first receiver claim. */
    public ReceiverProtocol.Claim arm(Attempt a,String manifest,java.util.List<String> digests,String snapshotId,String previousId) {
        var claim = new ReceiverProtocol.Claim(a.receiverKey(),manifest,digests);
        int count=claim.batchCount();
        if (count<0 || snapshotId==null || snapshotId.isBlank()) throw new IllegalArgumentException("invalid change set");
        return tx.execute(status -> {
            Pending p=requireOwner(lock(a.lane()).state(),a);
            if (p.manifestDigest()!=null && (!p.manifestDigest().equals(manifest)
                    || p.expectedBatches()!=count || !snapshotId.equals(p.snapshotId())
                    || !java.util.Objects.equals(p.previousSnapshotId(),previousId))) {
                conflict("pending change set is immutable");
            }
            jdbc.update("""
                    UPDATE eda_lane_state SET manifest_digest=?,expected_batches=?,snapshot_id=?,previous_snapshot_id=?
                     WHERE lane_id=?
                    """,manifest,count,snapshotId,previousId,a.lane().id());
            return claim;
        });
    }

    /** Failure releases only the attempt, never the pending batch nor its consumed sequence. */
    public void releaseAttempt(Attempt a) {
        tx.executeWithoutResult(status -> {
            requireOwner(lock(a.lane()).state(),a);
            jdbc.update("UPDATE eda_lane_state SET owner_token=NULL,lease_until=NULL WHERE lane_id=?",a.lane().id());
        });
    }

    /**
     * Called after verifying the receiver terminal receipt. Joins the caller's transaction so
     * run/checkpoint update can roll back together with local receipt and sequence advancement.
     */
    public Confirmation confirmTerminal(Attempt a,ReceiverProtocol.TerminalReceipt receipt) {
        return tx.execute(status -> {
            State state=lock(a.lane()).state();
            if (!receipt.laneId().equals(a.lane().id()) || receipt.sequence()!=a.sequence()
                    || !receipt.batchId().equals(a.batchId())) {
                conflict("terminal receipt refers to different lane or batch");
            }
            var existing = jdbc.query("""
                    SELECT batch_id,kind,digest,receipt_id,run_id FROM eda_delivery_terminal
                     WHERE lane_id=? AND delivery_sequence=?
                    """, (rs,n) -> new ReceiverProtocol.TerminalReceipt(a.lane().id(),a.sequence(),
                    rs.getString(1),ReceiverProtocol.TerminalKind.valueOf(rs.getString(2)),rs.getString(3),rs.getString(4)),
                    a.lane().id(),a.sequence());
            if (!existing.isEmpty()) {
                Long committedRun=jdbc.queryForObject("SELECT run_id FROM eda_delivery_terminal WHERE lane_id=? AND delivery_sequence=?",Long.class,a.lane().id(),a.sequence());
                if (!existing.get(0).equals(receipt) || committedRun==null || committedRun!=a.runId()) conflict("terminal receipt conflicts with committed record or run");
                return Confirmation.ALREADY_CONFIRMED;
            }
            Pending p=requireOwner(state,a);
            boolean validFinished=receipt.kind()==ReceiverProtocol.TerminalKind.FINISHED
                    && p.manifestDigest()!=null && receipt.digest().equals(p.manifestDigest());
            // An armed local manifest may not yet have reached receiver.claim. A trusted ABORTED
            // receipt can therefore be committed to the original plan (unclaimed abort) OR manifest
            // (claimed abort with no effects). Receiver is authoritative for the actual branch.
            boolean validAborted=receipt.kind()==ReceiverProtocol.TerminalKind.ABORTED
                    && (receipt.digest().equals(p.planDigest())
                        || (p.manifestDigest()!=null && receipt.digest().equals(p.manifestDigest())));
            if (!validFinished && !validAborted) {
                conflict("terminal receipt digest or type mismatch");
            }
            jdbc.update("""
                    INSERT INTO eda_delivery_terminal
                        (lane_id,delivery_sequence,run_id,batch_id,kind,digest,receipt_id)
                    VALUES (?,?,?,?,?,?,?)
                    """,a.lane().id(),a.sequence(),a.runId(),a.batchId(),receipt.kind().name(),
                    receipt.digest(),receipt.receiptId());
            jdbc.update("""
                    UPDATE eda_lane_state
                       SET last_consumed_sequence=?,last_baseline_sequence=?,pending_run_id=NULL,
                           pending_sequence=NULL,pending_batch_id=NULL,plan_digest=NULL,
                           manifest_digest=NULL,expected_batches=NULL,snapshot_id=NULL,
                           previous_snapshot_id=NULL,owner_token=NULL,lease_until=NULL
                     WHERE lane_id=?
                    """,a.sequence(),receipt.kind()==ReceiverProtocol.TerminalKind.FINISHED
                    ?a.sequence():state.committedBaselineSequence(),a.lane().id());
            return Confirmation.NEWLY_CONFIRMED;
        });
    }

    public State state(LaneKey lane) {
        return tx.execute(status->lock(lane).state());
    }

    private Locked lock(LaneKey lane) {
        return jdbc.queryForObject("""
                SELECT source_id,scope_key,target_id,active_generation,
                       last_consumed_sequence,last_baseline_sequence,pending_run_id,
                       pending_sequence,pending_batch_id,epoch,plan_digest,manifest_digest,
                       expected_batches,snapshot_id,previous_snapshot_id,owner_token,lease_until
                  FROM eda_lane_state WHERE lane_id=? FOR UPDATE
                """,(rs,n)->{
            if (!lane.sourceId().equals(rs.getString(1)) || !lane.scopeKey().equals(rs.getString(2))
                    || !lane.targetId().equals(rs.getString(3))) conflict("lane identity mismatch");
            Long run=rs.getObject(7,Long.class);
            OffsetDateTime until=rs.getObject(17,OffsetDateTime.class);
            Pending p=run==null?null:new Pending(run,rs.getLong(8),rs.getString(9),rs.getLong(10),
                    rs.getString(11),rs.getString(12),rs.getObject(13,Integer.class),rs.getString(14),
                    rs.getString(15),rs.getString(16),until==null?null:until.toInstant());
            return new Locked(new State(rs.getLong(5),rs.getLong(6),rs.getObject(4,Long.class),p));
        },lane.id());
    }

    private Pending requireOwner(State state,Attempt a) {
        Pending p=state.pending();
        if(p==null || p.runId()!=a.runId() || p.sequence()!=a.sequence() || !p.batchId().equals(a.batchId())
                || p.epoch()!=a.epoch() || !java.util.Objects.equals(p.ownerToken(),a.ownerToken())
                || p.leaseUntil()==null || !p.leaseUntil().isAfter(clock.instant())) {
            conflict("lane attempt fence lost");
        }
        return p;
    }

    private OffsetDateTime expiry() {return clock.instant().plus(lease).atOffset(ZoneOffset.UTC);}
    private static void conflict(String message) {throw new ConcurrentExtractionException(message);}
}
