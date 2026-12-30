package com.eda.delivery.protocol;

import com.eda.exception.ConcurrentExtractionException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import java.util.HashSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Transactional receiver ledger for offline fixtures only. The "business effect" is the event
 * receipt row itself. A real receiver must implement ReceiverProtocol in its business transaction.
 * This class is deliberately not a Spring component and performs no external communication.
 */
public final class JdbcFixtureReceiver implements ReceiverProtocol {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public JdbcFixtureReceiver(JdbcTemplate jdbc, PlatformTransactionManager tm) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private record Lane(String id, long consumed, long baseline, Long pendingSequence,
                        String pendingBatch, long epoch, String manifest, Integer expected) {}

    private void initialize(String lane) {
        try {
            tx.executeWithoutResult(status -> jdbc.update("INSERT INTO fixture_receiver_lane (lane_id, consumed_sequence, baseline_sequence, accepted_epoch) VALUES (?, 0, 0, 0)", lane));
        } catch (DuplicateKeyException existing) {
            // Caller invokes receiver from outside an EDA transaction; unique row initialized earlier.
        }
    }

    private Lane lock(String lane) {
        try {
            return jdbc.queryForObject("""
                SELECT lane_id, consumed_sequence, baseline_sequence, pending_sequence,
                       pending_batch, accepted_epoch, manifest_digest, expected_batches
                  FROM fixture_receiver_lane WHERE lane_id=? FOR UPDATE
                """, (rs,n) -> new Lane(rs.getString(1),rs.getLong(2),rs.getLong(3),
                rs.getObject(4,Long.class),rs.getString(5),rs.getLong(6),rs.getString(7),
                rs.getObject(8,Integer.class)), lane);
        } catch (EmptyResultDataAccessException unknown) {
            throw new ConcurrentExtractionException("receiver lane not claimed");
        }
    }

    @Override
    public void claim(Claim claim) {
        Key k = claim.key();
        initialize(k.laneId());
        tx.executeWithoutResult(status -> {
            Lane lane = lock(k.laneId());
            requireNext(lane,k);
            if (lane.pendingSequence() != null) {
                if (!samePending(lane,k) || k.epoch() < lane.epoch()
                        || !claim.manifestDigest().equals(lane.manifest())
                        || claim.batchCount() != lane.expected()) {
                    conflict("receiver claim conflicts with pending batch");
                }
            } else if (k.epoch() <= lane.epoch()) {
                // Epochs are lane-monotonic, not per batch.
                conflict("receiver claim fence is stale");
            }
            if (lane.pendingSequence() == null) {
                for (int i=0;i<claim.batchCount();i++) {
                    jdbc.update("INSERT INTO fixture_receiver_expected (lane_id,delivery_sequence,ordinal,digest) VALUES (?,?,?,?)",
                            k.laneId(),k.sequence(),i,claim.orderedBatchDigests().get(i));
                }
            } else {
                List<String> expected=jdbc.queryForList("SELECT digest FROM fixture_receiver_expected WHERE lane_id=? AND delivery_sequence=? ORDER BY ordinal",String.class,k.laneId(),k.sequence());
                if (!expected.equals(claim.orderedBatchDigests())) conflict("receiver expected manifest changed");
            }
            jdbc.update("""
                    UPDATE fixture_receiver_lane SET pending_sequence=?, pending_batch=?,
                    accepted_epoch=?, manifest_digest=?, expected_batches=? WHERE lane_id=?
                    """, k.sequence(), k.batchId(), k.epoch(), claim.manifestDigest(), claim.batchCount(), k.laneId());
        });
    }

    @Override
    public String apply(Claim claim, Batch batch) {
        Key k = claim.key();
        try {
            return tx.execute(status -> {
            Lane lane = lock(k.laneId());
            requireClaim(lane,claim);
            if (batch.ordinal() >= claim.batchCount()) conflict("batch ordinal outside manifest");
            String digest = batch.digest();
            List<String> expected=jdbc.queryForList("""
                    SELECT digest FROM fixture_receiver_expected WHERE lane_id=? AND delivery_sequence=? AND ordinal=?
                    """,String.class,k.laneId(),k.sequence(),batch.ordinal());
            if (expected.size()!=1 || !expected.get(0).equals(digest)
                    || !claim.orderedBatchDigests().get(batch.ordinal()).equals(digest)) {
                conflict("batch digest not committed by frozen manifest");
            }
            List<String> prior = jdbc.queryForList("""
                    SELECT digest FROM fixture_receiver_batch WHERE lane_id=? AND delivery_sequence=? AND ordinal=?
                    """, String.class, k.laneId(),k.sequence(),batch.ordinal());
            if (!prior.isEmpty()) {
                if (!prior.get(0).equals(digest)) conflict("same ordinal has different digest");
                return prior.get(0);
            }
            long count = acceptedCount(k);
            if (count != batch.ordinal()) conflict("receiver batch ordinals must be contiguous");
            var distinct = new HashSet<String>();
            for (Event event : batch.events()) {
                if (!distinct.add(event.eventId()) || Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT CASE WHEN COUNT(*) > 0 THEN TRUE ELSE FALSE END FROM fixture_receiver_event
                          WHERE lane_id=? AND delivery_sequence=? AND event_id=?
                        """,Boolean.class,k.laneId(),k.sequence(),event.eventId()))) {
                    conflict("duplicate event identity");
                }
            }
            for (Event event : batch.events()) {
                // Fixture business effect and idempotency record are the same row.
                jdbc.update("""
                        INSERT INTO fixture_receiver_event
                            (lane_id, delivery_sequence,event_id,payload_digest,ordinal)
                        VALUES (?,?,?,?,?)
                        """,k.laneId(),k.sequence(),event.eventId(),event.payloadDigest(),batch.ordinal());
            }
            jdbc.update("""
                    INSERT INTO fixture_receiver_batch (lane_id, delivery_sequence, ordinal, digest)
                    VALUES (?,?,?,?)
                    """,k.laneId(),k.sequence(),batch.ordinal(),digest);
            return digest;
            });
        } catch (DuplicateKeyException duplicate) {
            // Outside the rolled-back receiver transaction: stable protocol conflict.
            throw new ConcurrentExtractionException("duplicate receiver event or batch identity");
        }
    }

    @Override
    public TerminalReceipt finish(Claim claim) {
        Key k = claim.key();
        return tx.execute(status -> {
            Lane lane = lock(k.laneId());
            Optional<TerminalReceipt> existing = terminal(k.laneId(),k.sequence());
            if (existing.isPresent()) return sameTerminal(existing.get(),k,TerminalKind.FINISHED,claim.manifestDigest());
            requireClaim(lane, claim);
            if (acceptedCount(k) != claim.batchCount()) conflict("receiver manifest incomplete");
            Digester verifier = new Digester("eda-receiver-manifest-v1");
            verifier.add(Integer.toString(claim.batchCount()));
            jdbc.query("""
                    SELECT digest FROM fixture_receiver_batch WHERE lane_id=? AND delivery_sequence=?
                    ORDER BY ordinal
                    """, rs -> { verifier.add(rs.getString(1)); }, k.laneId(),k.sequence());
            if (!claim.manifestDigest().equals(verifier.finish())) conflict("receiver manifest digest mismatch");
            return commitTerminal(lane,k,TerminalKind.FINISHED,claim.manifestDigest());
        });
    }

    @Override
    public TerminalReceipt abortClaimed(Claim claim) {
        Key k = claim.key();
        return tx.execute(status -> {
            Lane lane = lock(k.laneId());
            Optional<TerminalReceipt> existing = terminal(k.laneId(),k.sequence());
            if (existing.isPresent()) return sameTerminal(existing.get(),k,TerminalKind.ABORTED,claim.manifestDigest());
            requireClaim(lane,claim);
            // A fixture cannot roll back already committed event batches; preserve pending for recovery.
            if (acceptedCount(k) != 0) conflict("receiver has applied effects; reconcile or finish required");
            return commitTerminal(lane,k,TerminalKind.ABORTED,claim.manifestDigest());
        });
    }

    @Override
    public TerminalReceipt abortUnclaimed(Key k, String planDigest) {
        ReceiverProtocol.requireDigest(planDigest);
        initialize(k.laneId());
        return tx.execute(status -> {
            Lane lane = lock(k.laneId());
            Optional<TerminalReceipt> existing = terminal(k.laneId(),k.sequence());
            if (existing.isPresent()) return sameTerminal(existing.get(),k,TerminalKind.ABORTED,planDigest);
            requireNext(lane,k);
            if (lane.pendingSequence() != null || k.epoch() <= lane.epoch()) {
                conflict("unclaimed abort conflicts with existing receiver claim");
            }
            return commitTerminal(lane,k,TerminalKind.ABORTED,planDigest);
        });
    }

    @Override
    public Optional<TerminalReceipt> terminal(String laneId, long sequence) {
        List<TerminalReceipt> results = jdbc.query("""
                SELECT lane_id, delivery_sequence,batch_id,kind,digest,receipt_id
                  FROM fixture_receiver_terminal WHERE lane_id=? AND delivery_sequence=?
                """, (rs,n) -> new TerminalReceipt(rs.getString(1),rs.getLong(2),rs.getString(3),
                TerminalKind.valueOf(rs.getString(4)),rs.getString(5),rs.getString(6)), laneId, sequence);
        return results.stream().findFirst();
    }

    private TerminalReceipt commitTerminal(Lane lane,Key k,TerminalKind kind,String digest) {
        String receipt = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO fixture_receiver_terminal
                    (lane_id, delivery_sequence,batch_id,kind,digest,receipt_id)
                VALUES (?,?,?,?,?,?)
                """,k.laneId(),k.sequence(),k.batchId(),kind.name(),digest,receipt);
        jdbc.update("""
                UPDATE fixture_receiver_lane SET consumed_sequence=?, baseline_sequence=?,
                    pending_sequence=NULL,pending_batch=NULL,accepted_epoch=?,manifest_digest=NULL,expected_batches=NULL
                WHERE lane_id=?
                """,k.sequence(),kind==TerminalKind.FINISHED?k.sequence():lane.baseline(),
                k.epoch(), k.laneId());
        return new TerminalReceipt(k.laneId(),k.sequence(),k.batchId(),kind,digest,receipt);
    }

    private long acceptedCount(Key k) {
        Long n=jdbc.queryForObject("SELECT COUNT(*) FROM fixture_receiver_batch WHERE lane_id=? AND delivery_sequence=?",
                Long.class,k.laneId(),k.sequence());
        return n == null ? 0 : n;
    }

    private static void requireNext(Lane lane,Key k) {
        if (k.sequence()!=lane.consumed()+1) conflict("receiver sequence is not next");
    }

    private static boolean samePending(Lane lane,Key k) {
        return lane.pendingSequence()!=null && lane.pendingSequence()==k.sequence()
                && k.batchId().equals(lane.pendingBatch());
    }

    private static void requireClaim(Lane lane,Claim c) {
        Key k=c.key();
        requireNext(lane,k);
        if (!samePending(lane,k) || k.epoch()!=lane.epoch()
                || !c.manifestDigest().equals(lane.manifest()) || c.batchCount()!=lane.expected()) {
            conflict("receiver claim missing or fence stale");
        }
    }

    private static TerminalReceipt sameTerminal(TerminalReceipt old,Key k,TerminalKind kind,String digest) {
        if (!old.batchId().equals(k.batchId()) || old.kind()!=kind || !old.digest().equals(digest)) {
            conflict("terminal receipt conflict");
        }
        return old;
    }

    private static void conflict(String message) {
        throw new ConcurrentExtractionException(message);
    }
}
