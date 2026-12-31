package com.eda.mvp;

import com.eda.config.ApiSecurityProperties.Role;
import com.eda.config.ApiSecurityProperties.Token;
import com.eda.control.ExecutionPort;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.exception.ConcurrentExtractionException;
import com.eda.mvp.MvpDataSourceService.DataSourceView;
import com.eda.mvp.MvpMappingAssemblyService.BindingView;
import com.eda.mvp.MvpMappingAssemblyService.TransformedObservation;
import com.eda.mvp.MvpModelService.ModelView;
import com.eda.platform.PlatformPlanningV2.Entry;
import com.eda.platform.PlatformPlanningV2.Projection;
import com.eda.platform.PlatformStoredCodec;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * ExecutionPort implementation ("mvp-v1") bridging dynamic JDBC/REST datasources,
 * declarative LowCodeMappingV1, and the platform canonical record store.
 */
@Component
@ConditionalOnProperty(prefix = "eda.mvp", name = "enabled", havingValue = "true")
public final class MvpExecutionPort implements ExecutionPort {
    private static final String ZERO_DIGEST = "0".repeat(64);

    public interface PostCommitListener {
        void onBindingCommitted(String bindingId);
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final MvpDataSourceService dataSources;
    private final MvpModelService models;
    private final MvpMappingAssemblyService assembly;
    private final ObjectProvider<PostCommitListener> listeners;

    public MvpExecutionPort(
            JdbcTemplate jdbc,
            PlatformTransactionManager txManager,
            ObjectMapper mapper,
            MvpDataSourceService dataSources,
            MvpModelService models,
            MvpMappingAssemblyService assembly,
            ObjectProvider<PostCommitListener> listeners
    ) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.mapper = mapper;
        this.dataSources = dataSources;
        this.models = models;
        this.assembly = assembly;
        this.listeners = listeners;
    }

    @Override
    public String id() { return MvpMappingAssemblyService.ENGINE_ID; }

    @Override
    public List<Choice> choices(Token actor) {
        return assembly.listBindings(actor).stream()
                .map(b -> new Choice(id(), b.datasourceId(), b.scopeKey(), b.accessMode(), b.targetId()))
                .toList();
    }

    private BindingView verifiedBinding(Token actor, Route r) {
        if (!actor.allows(r.source(), r.scope(), r.target())) {
            throw new IllegalArgumentException("route access denied");
        }
        BindingView b = assembly.findBindingByRoute(r.source(), r.scope(), r.mode(), r.target());
        if (b == null) throw new IllegalArgumentException("mvp route binding not registered");
        DataSourceView ds = dataSources.findPublished(b.datasourceId())
                .orElseThrow(BindingDriftException::new);
        ModelView model = models.findPublished(b.modelId())
                .orElseThrow(BindingDriftException::new);
        if (!b.sourceVersion().equals(ds.registrationVersion()) || !b.modelDigest().equals(model.modelDigest())) {
            throw new BindingDriftException();
        }
        return b;
    }

    @Override
    public String resolve(Token actor, Route r) {
        return verifiedBinding(actor, r).bindingDigest();
    }

    private Optional<Result> findByKey(String bindingId, String key) {
        return jdbc.query("""
                SELECT run_id, sequence_no, state
                FROM eda_mvp_observation_history
                WHERE binding_id = ? AND idempotency_key = ?
                """, (rs, i) -> new Result(rs.getString(1), rs.getLong(2), rs.getString(3)), bindingId, key)
                .stream().findFirst();
    }

    @Override
    public Result start(Token actor, Route r, String expectedVersion, String key) {
        BindingView b = verifiedBinding(actor, r);
        if (!b.bindingDigest().equals(expectedVersion)) {
            throw new BindingDriftException();
        }
        Optional<Result> prior = findByKey(b.id(), key);
        if (prior.isPresent()) return prior.get();

        DataSourceView ds = dataSources.findPublished(b.datasourceId()).orElseThrow(BindingDriftException::new);
        ModelView model = models.findPublished(b.modelId()).orElseThrow(BindingDriftException::new);

        Long currentOrdinal = jdbc.queryForObject(
                "SELECT last_ordinal FROM eda_mvp_checkpoint WHERE binding_id = ?", Long.class, b.id());
        long candidateOrdinal = (currentOrdinal == null ? 0L : currentOrdinal) + 1L;

        // Read source and compute validated canonical target projection outside DB transaction lock
        TransformedObservation transformed = assembly.transformLive(ds, model, b.sourceFields(), b.rules(), candidateOrdinal);
        OffsetDateTime capturedAt = OffsetDateTime.now(ZoneOffset.UTC);

        Result committed = tx.execute(status -> {
            var cp = jdbc.query("""
                    SELECT last_ordinal, last_sequence, projection_hex
                    FROM eda_mvp_checkpoint
                    WHERE binding_id = ? FOR UPDATE
                    """, (rs, i) -> new CheckpointRow(rs.getLong(1), rs.getLong(2), rs.getString(3)), b.id())
                    .stream().findFirst().orElseThrow();

            Optional<Result> concurrent = findByKey(b.id(), key);
            if (concurrent.isPresent()) return concurrent.get();

            // Prevent concurrent stale-snapshot overwrite if another run committed while external I/O was in flight
            if (cp.lastOrdinal() + 1L != candidateOrdinal) {
                throw new ConcurrentExtractionException("concurrent run advanced binding checkpoint");
            }

            // Re-verify datasource, model, and binding have not been disabled or modified during external I/O
            BindingView latestBinding = assembly.findBindingByRoute(r.source(), r.scope(), r.mode(), r.target());
            DataSourceView currentDs = dataSources.findPublished(b.datasourceId()).orElseThrow(BindingDriftException::new);
            ModelView currentModel = models.findPublished(b.modelId()).orElseThrow(BindingDriftException::new);
            if (latestBinding == null
                    || !latestBinding.bindingDigest().equals(expectedVersion)
                    || !b.sourceVersion().equals(currentDs.registrationVersion())
                    || !b.modelDigest().equals(currentModel.modelDigest())) {
                throw new BindingDriftException();
            }

            long nextOrdinal = cp.lastOrdinal() + 1L;
            long nextSeq = cp.lastSequence() + 1L;
            Projection prev = (cp.projectionHex() == null || cp.projectionHex().isEmpty())
                    ? Projection.empty()
                    : PlatformStoredCodec.decodeProjection(HexFormat.of().parseHex(cp.projectionHex()));
            Projection next = transformed.targetProjection();

            DiffStats diff = applyCanonicalDiff(b, currentModel, prev, next, nextSeq, capturedAt);
            String nextHex = HexFormat.of().formatHex(PlatformStoredCodec.encodeProjection(next));
            String runId = "mvp-" + UUID.randomUUID();
            String receiptId = "rcpt-" + computeReceiptDigest(b.id(), nextSeq, next.digest()).substring(0, 24);
            String coverageDigest = computeCoverageDigest(currentDs.id(), currentDs.scopeKey(), currentDs.registrationVersion(),
                    nextOrdinal, transformed.rawObservation().sourceProjection().digest());

            jdbc.update("""
                    UPDATE eda_mvp_checkpoint
                    SET last_ordinal = ?, last_sequence = ?, projection_digest = ?, projection_hex = ?,
                        last_receipt_id = ?, captured_at = ?
                    WHERE binding_id = ?
                    """, nextOrdinal, nextSeq, next.digest(), nextHex, receiptId, capturedAt, b.id());

            jdbc.update("""
                    INSERT INTO eda_mvp_observation_history(
                        run_id, binding_id, idempotency_key, actor, sequence_no, source_version,
                        source_ordinal, source_revision, source_digest, coverage_digest,
                        mapping_digest, target_digest, upserted_count, deleted_count,
                        state, receipt_id, captured_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'FINISHED', ?, ?)
                    """, runId, b.id(), key, actor.principalId(), nextSeq, currentDs.registrationVersion(),
                    nextOrdinal, transformed.rawObservation().revision(),
                    transformed.rawObservation().sourceProjection().digest(), coverageDigest,
                    b.mappingDigest(), next.digest(), diff.upserted(), diff.deleted(),
                    receiptId, capturedAt);

            return new Result(runId, nextSeq, "FINISHED");
        });

        // Best-effort post-commit hook to keep dependent cross-system associations fresh
        listeners.orderedStream().forEach(l -> {
            try { l.onBindingCommitted(b.id()); } catch (RuntimeException ignored) {}
        });
        return Objects.requireNonNull(committed);
    }

    private record CheckpointRow(long lastOrdinal, long lastSequence, String projectionHex) {}
    private record DiffStats(int upserted, int deleted) {}

    private DiffStats applyCanonicalDiff(
            BindingView b,
            ModelView model,
            Projection prev,
            Projection next,
            long nextSeq,
            OffsetDateTime now
    ) {
        int upserted = 0;
        int deleted = 0;
        Map<String, Entry> prevEntries = prev.entries();
        Map<String, Entry> nextEntries = next.entries();

        for (var kv : nextEntries.entrySet()) {
            Entry nextEntry = kv.getValue();
            Entry prevEntry = prevEntries.get(kv.getKey());
            if (prevEntry != null && prevEntry.payload().digest().equals(nextEntry.payload().digest())) {
                continue;
            }
            String recordId = nextEntry.key().id();
            String fieldsJson = serializeRecordFields(nextEntry);
            String payloadHex = HexFormat.of().formatHex(nextEntry.payload().bytes());
            int updated = jdbc.update("""
                    UPDATE eda_canonical_record
                    SET container_key = ?, resource_type = ?, fields_json = ?, payload_hex = ?,
                        source_version = ?, mapping_digest = ?, sequence_no = ?, updated_at = ?
                    WHERE model_id = ? AND source_id = ? AND scope_key = ? AND record_id = ?
                    """, model.containerKey(), model.resourceType(), fieldsJson, payloadHex,
                    b.sourceVersion(), b.mappingDigest(), nextSeq, now,
                    model.id(), b.datasourceId(), b.scopeKey(), recordId);
            if (updated == 0) {
                jdbc.update("""
                        INSERT INTO eda_canonical_record(
                            model_id, source_id, scope_key, container_key, resource_type, record_id,
                            fields_json, payload_hex, source_version, mapping_digest, sequence_no, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, model.id(), b.datasourceId(), b.scopeKey(), model.containerKey(),
                        model.resourceType(), recordId, fieldsJson, payloadHex,
                        b.sourceVersion(), b.mappingDigest(), nextSeq, now);
            }
            upserted++;
        }

        for (var kv : prevEntries.entrySet()) {
            if (!nextEntries.containsKey(kv.getKey())) {
                String recordId = kv.getValue().key().id();
                deleted += jdbc.update("""
                        DELETE FROM eda_canonical_record
                        WHERE model_id = ? AND source_id = ? AND scope_key = ? AND record_id = ?
                        """, model.id(), b.datasourceId(), b.scopeKey(), recordId);
            }
        }
        return new DiffStats(upserted, deleted);
    }

    private String serializeRecordFields(Entry entry) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (var kv : entry.payload().fields().entrySet()) {
            CanonicalTypedValue v = kv.getValue();
            Map<String, Object> cell = new LinkedHashMap<>();
            cell.put("type", v.type().name());
            cell.put("value", v.type() == Type.NULL ? null : v.value());
            out.put(kv.getKey(), cell);
        }
        try {
            return mapper.writeValueAsString(out);
        } catch (IOException e) {
            throw new IllegalStateException("failed to serialize canonical record fields", e);
        }
    }

    private static String computeReceiptDigest(String bindingId, long seq, String digest) {
        var d = new ReceiverProtocol.Digester("eda-mvp-receipt-v1");
        d.add(bindingId);
        d.add(Long.toString(seq));
        d.add(digest);
        return d.finish();
    }

    public static String computeCoverageDigest(String sourceId, String scopeKey, String regVer, long ordinal, String projDigest) {
        var d = new ReceiverProtocol.Digester("eda-mvp-full-coverage-v1");
        d.add(sourceId);
        d.add(scopeKey);
        d.add(regVer);
        d.add(Long.toString(ordinal));
        d.add(projDigest);
        return d.finish();
    }

    @Override
    public Result inspect(Token actor, Route r, String nativeId, Long sequence) {
        return inspectAll(actor, r, List.of(new RunRef(nativeId, sequence))).get(0);
    }

    @Override
    public List<Result> inspectAll(Token actor, Route r, List<RunRef> refs) {
        if (refs.isEmpty()) return List.of();
        if (!actor.allows(r.source(), r.scope(), r.target())) {
            throw new IllegalArgumentException("route access denied");
        }
        BindingView b = assembly.findBindingByRoute(r.source(), r.scope(), r.mode(), r.target());
        if (b == null) throw new IllegalArgumentException("mvp route binding not registered");

        List<String> ids = refs.stream().map(RunRef::nativeId).filter(Objects::nonNull).distinct().toList();
        Map<String, Result> byRunId = new HashMap<>();
        if (!ids.isEmpty()) {
            String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
            List<Object> params = new ArrayList<>();
            params.add(b.id());
            params.addAll(ids);
            boolean isObserver = actor.roles().contains(Role.OBSERVER);
            jdbc.query("SELECT run_id, sequence_no, state FROM eda_mvp_observation_history WHERE binding_id = ? AND run_id IN (" + placeholders + ")",
                    (RowCallbackHandler) rs -> {
                        String rid = rs.getString(1);
                        long seq = rs.getLong(2);
                        String st = isObserver ? rs.getString(3) : "HISTORICAL";
                        byRunId.put(rid, new Result(rid, seq, st));
                    }, params.toArray());
        }
        return refs.stream().map(ref -> {
            if (ref.nativeId() == null) return new Result(null, ref.sequence(), "UNCONFIRMED");
            return byRunId.getOrDefault(ref.nativeId(), new Result(ref.nativeId(), ref.sequence(), "NOT_FOUND"));
        }).toList();
    }

    @Override
    public Result recover(Token actor, Route r, String initiatingPrincipal, String key,
                          String nativeId, Long sequence, RecoveryAction action) {
        if (!actor.allows(r.source(), r.scope(), r.target())) {
            throw new IllegalArgumentException("route access denied");
        }
        BindingView b = assembly.findBindingByRoute(r.source(), r.scope(), r.mode(), r.target());
        if (b == null) throw new IllegalArgumentException("mvp route binding not registered");

        if (nativeId != null) {
            if (action == RecoveryAction.CANCEL || action == RecoveryAction.ABORT) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "run is already terminal");
            }
            return inspect(actor, r, nativeId, sequence);
        }

        Optional<Result> existing = findByKey(b.id(), key);
        if (existing.isPresent()) {
            if (action == RecoveryAction.CANCEL || action == RecoveryAction.ABORT) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "run is already terminal");
            }
            return existing.get();
        }

        return switch (action) {
            case RESUME -> start(actor, r, resolve(actor, r), key);
            case RECONCILE -> new Result(null, sequence, "UNCONFIRMED");
            case ABORT, CANCEL -> recordAbortedUnconfirmedRun(b, initiatingPrincipal != null ? initiatingPrincipal : actor.principalId(), key);
        };
    }

    private Result recordAbortedUnconfirmedRun(BindingView b, String principal, String key) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return Objects.requireNonNull(tx.execute(status -> {
            jdbc.queryForObject("SELECT last_sequence FROM eda_mvp_checkpoint WHERE binding_id = ? FOR UPDATE",
                    Long.class, b.id());
            Optional<Result> concurrent = findByKey(b.id(), key);
            if (concurrent.isPresent()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "run is already terminal");
            }
            Long minNeg = jdbc.queryForObject(
                    "SELECT COALESCE(MIN(sequence_no), 0) FROM eda_mvp_observation_history WHERE binding_id = ? AND sequence_no < 0",
                    Long.class, b.id());
            long abortSeq = (minNeg == null ? 0L : minNeg) - 1L;
            String runId = "mvp-abort-" + UUID.randomUUID();
            String receiptId = "rcpt-" + computeReceiptDigest(b.id(), abortSeq, ZERO_DIGEST).substring(0, 24);
            jdbc.update("""
                    INSERT INTO eda_mvp_observation_history(
                        run_id, binding_id, idempotency_key, actor, sequence_no, source_version,
                        source_ordinal, source_revision, source_digest, coverage_digest,
                        mapping_digest, target_digest, upserted_count, deleted_count,
                        state, receipt_id, captured_at
                    ) VALUES (?, ?, ?, ?, ?, ?, 0, 'aborted', ?, ?, ?, ?, 0, 0, 'ABORTED', ?, ?)
                    """, runId, b.id(), key, principal, abortSeq, b.sourceVersion(),
                    ZERO_DIGEST, ZERO_DIGEST, b.mappingDigest(), ZERO_DIGEST, receiptId, now);
            return new Result(runId, abortSeq, "ABORTED");
        }));
    }
}
