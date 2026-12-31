package com.eda.mvp;

import com.eda.config.ApiSecurityProperties.Role;
import com.eda.config.ApiSecurityProperties.Token;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.mvp.MvpDataSourceService.DataSourceView;
import com.eda.mvp.MvpMappingAssemblyService.BindingView;
import com.eda.mvp.MvpModelService.FieldDef;
import com.eda.mvp.MvpModelService.ModelView;
import com.eda.platform.PlatformPlanningV2.FullReferenceObservation;
import com.eda.platform.PlatformPlanningV2.Projection;
import com.eda.platform.PlatformStoredCodec;
import com.eda.product.BusinessAssociation;
import com.eda.product.BusinessAssociation.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
@ConditionalOnProperty(prefix = "eda.mvp", name = "enabled", havingValue = "true")
public class MvpAssociationService implements MvpExecutionPort.PostCommitListener {
    private static final String ID_PATTERN = "[A-Za-z0-9_-]{1,120}";
    private static final Duration ASYNC_MAX_AGE = Duration.ofDays(7);
    private static final Duration ASYNC_MAX_SKEW = Duration.ofDays(7);

    public record FieldPair(String leftField, String rightField) {
        public FieldPair {
            if (leftField == null || leftField.isBlank() || rightField == null || rightField.isBlank()) {
                throw new IllegalArgumentException("both leftField and rightField are required");
            }
            leftField = leftField.strip();
            rightField = rightField.strip();
        }
    }

    public record RuleDraft(
            String id,
            String title,
            String description,
            String leftBindingId,
            String rightBindingId,
            List<FieldPair> fieldPairs,
            Cardinality cardinality,
            MissingPolicy missingPolicy,
            UnmatchedPolicy unmatchedPolicy
    ) {
        public RuleDraft {
            if (id == null || !id.matches(ID_PATTERN)) throw new IllegalArgumentException("invalid association rule id");
            title = title == null ? "" : title.strip();
            description = description == null ? "" : description.strip();
            if (title.isEmpty() || title.length() > 120 || description.length() > 1000) {
                throw new IllegalArgumentException("invalid title or description");
            }
            if (leftBindingId == null || rightBindingId == null || leftBindingId.equals(rightBindingId)) {
                throw new IllegalArgumentException("distinct leftBindingId and rightBindingId required");
            }
            if (fieldPairs == null || fieldPairs.isEmpty() || fieldPairs.size() > BusinessAssociation.MAX_FIELDS) {
                throw new IllegalArgumentException("1 to 8 fieldPairs required");
            }
            for (FieldPair p : fieldPairs) {
                if (p == null) throw new IllegalArgumentException("fieldPair entry must not be null");
            }
            fieldPairs = List.copyOf(fieldPairs);
            cardinality = cardinality == null ? Cardinality.ONE_TO_MANY : cardinality;
            missingPolicy = missingPolicy == null ? MissingPolicy.ALLOW_UNMATCHED : missingPolicy;
            unmatchedPolicy = unmatchedPolicy == null ? UnmatchedPolicy.ALLOW_UNMATCHED : unmatchedPolicy;
        }
    }

    public record SnapshotSummary(
            String ruleVersion,
            String vectorDigest,
            long leftSequence,
            long rightSequence,
            String leftDigest,
            String rightDigest,
            String status,
            String reason,
            int matchedCount,
            int unmatchedLeft,
            int unmatchedRight,
            OffsetDateTime evaluatedAt
    ) {}

    public record RuleView(
            String id,
            String title,
            String description,
            String leftBindingId,
            String leftDatasourceId,
            String leftScopeKey,
            String leftModelId,
            String rightBindingId,
            String rightDatasourceId,
            String rightScopeKey,
            String rightModelId,
            List<FieldPair> fieldPairs,
            Cardinality cardinality,
            MissingPolicy missingPolicy,
            UnmatchedPolicy unmatchedPolicy,
            String ruleVersion,
            int revision,
            boolean active,
            String updatedBy,
            OffsetDateTime updatedAt,
            SnapshotSummary latestSnapshot
    ) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final MvpDataSourceService dataSources;
    private final MvpMappingAssemblyService mappings;
    private final MvpModelService models;

    public MvpAssociationService(
            JdbcTemplate jdbc,
            PlatformTransactionManager txManager,
            ObjectMapper mapper,
            MvpDataSourceService dataSources,
            MvpMappingAssemblyService mappings,
            MvpModelService models
    ) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.mapper = mapper;
        this.dataSources = dataSources;
        this.mappings = mappings;
        this.models = models;
    }

    private boolean visibleTo(Token actor, BindingView left, BindingView right) {
        return actor.allows(left.datasourceId(), left.scopeKey(), left.targetId())
                && actor.allows(right.datasourceId(), right.scopeKey(), right.targetId());
    }

    private void requireDualAccess(Token actor, BindingView left, BindingView right) {
        if (!visibleTo(actor, left, right)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "association rule not found");
        }
    }

    private BusinessAssociation.Model compileAssociationModel(
            String ruleId,
            BindingView leftB,
            ModelView leftM,
            BindingView rightB,
            ModelView rightM,
            List<FieldPair> pairs,
            Cardinality cardinality,
            MissingPolicy missingPolicy,
            UnmatchedPolicy unmatchedPolicy
    ) {
        Map<String, Type> leftTypes = new HashMap<>();
        for (FieldDef f : leftM.fields()) leftTypes.put(f.name(), f.type());
        Map<String, Type> rightTypes = new HashMap<>();
        for (FieldDef f : rightM.fields()) rightTypes.put(f.name(), f.type());

        List<Field> leftFields = new ArrayList<>(pairs.size());
        List<Field> rightFields = new ArrayList<>(pairs.size());
        for (FieldPair pair : pairs) {
            Type lt = leftTypes.get(pair.leftField());
            Type rt = rightTypes.get(pair.rightField());
            if (lt == null) throw new IllegalArgumentException("unknown left model field: " + pair.leftField());
            if (rt == null) throw new IllegalArgumentException("unknown right model field: " + pair.rightField());
            if (lt != rt) {
                throw new IllegalArgumentException("field type mismatch between "
                        + pair.leftField() + " (" + lt + ") and " + pair.rightField() + " (" + rt + ")");
            }
            leftFields.add(new Field(pair.leftField(), lt));
            rightFields.add(new Field(pair.rightField(), rt));
        }

        SourceSpec leftSource = new SourceSpec(leftB.datasourceId(), leftB.scopeKey(), leftB.bindingDigest());
        SourceSpec rightSource = new SourceSpec(rightB.datasourceId(), rightB.scopeKey(), rightB.bindingDigest());
        Entity leftEntity = new Entity(leftSource, leftM.containerKey(), leftM.resourceType(), leftFields);
        Entity rightEntity = new Entity(rightSource, rightM.containerKey(), rightM.resourceType(), rightFields);
        Rule compiledRule = new Rule(ruleId, leftEntity, rightEntity, cardinality, missingPolicy, unmatchedPolicy);
        return new BusinessAssociation.Model("assoc-" + ruleId, List.of(compiledRule), ASYNC_MAX_AGE, ASYNC_MAX_SKEW);
    }

    private record ActiveEndpoints(DataSourceView leftDs, ModelView leftM, DataSourceView rightDs, ModelView rightM) {}

    private ActiveEndpoints requireActivePublishedEndpoints(BindingView leftB, BindingView rightB) {
        DataSourceView leftDs = dataSources.findPublished(leftB.datasourceId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "left datasource is not published"));
        DataSourceView rightDs = dataSources.findPublished(rightB.datasourceId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "right datasource is not published"));
        ModelView leftM = models.findPublished(leftB.modelId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "left model is not published"));
        ModelView rightM = models.findPublished(rightB.modelId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "right model is not published"));
        if (!leftB.sourceVersion().equals(leftDs.registrationVersion())
                || !leftB.modelDigest().equals(leftM.modelDigest())
                || !rightB.sourceVersion().equals(rightDs.registrationVersion())
                || !rightB.modelDigest().equals(rightM.modelDigest())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "route binding has drifted from republished datasource or model; re-assemble mapping first");
        }
        return new ActiveEndpoints(leftDs, leftM, rightDs, rightM);
    }

    public RuleView saveAndPublish(Token actor, RuleDraft draft) {
        MvpAuth.requireAdmin(actor);
        BindingView leftB = mappings.requireBinding(draft.leftBindingId());
        BindingView rightB = mappings.requireBinding(draft.rightBindingId());
        requireDualAccess(actor, leftB, rightB);

        ActiveEndpoints active = requireActivePublishedEndpoints(leftB, rightB);
        BusinessAssociation.Model compiled = compileAssociationModel(
                draft.id(), leftB, active.leftM(), rightB, active.rightM(), draft.fieldPairs(),
                draft.cardinality(), draft.missingPolicy(), draft.unmatchedPolicy()
        );
        String pairsJson = encodePairs(draft.fieldPairs());

        try {
            tx.executeWithoutResult(status -> {
                var existing = jdbc.query("SELECT revision FROM eda_association_rule WHERE id = ? FOR UPDATE",
                        (rs, i) -> rs.getInt(1), draft.id()).stream().findFirst();
                if (existing.isEmpty()) {
                    jdbc.update("""
                            INSERT INTO eda_association_rule(
                                id, title, description, left_binding_id, right_binding_id,
                                cardinality, missing_policy, unmatched_policy, field_pairs_json,
                                rule_version, revision, active, updated_by
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, TRUE, ?)
                            """, draft.id(), draft.title(), draft.description(), leftB.id(), rightB.id(),
                            draft.cardinality().name(), draft.missingPolicy().name(), draft.unmatchedPolicy().name(),
                            pairsJson, compiled.version(), actor.principalId());
                } else {
                    jdbc.update("""
                            UPDATE eda_association_rule
                            SET title = ?, description = ?, left_binding_id = ?, right_binding_id = ?,
                                cardinality = ?, missing_policy = ?, unmatched_policy = ?, field_pairs_json = ?,
                                rule_version = ?, revision = revision + 1, active = TRUE,
                                updated_by = ?, updated_at = CURRENT_TIMESTAMP
                            WHERE id = ?
                            """, draft.title(), draft.description(), leftB.id(), rightB.id(),
                            draft.cardinality().name(), draft.missingPolicy().name(), draft.unmatchedPolicy().name(),
                            pairsJson, compiled.version(), actor.principalId(), draft.id());
                }
            });
        } catch (DuplicateKeyException dup) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        // Immediately evaluate if both bindings already have committed data
        evaluateInternal(draft.id());
        return get(actor, draft.id());
    }

    public List<RuleView> list(Token actor) {
        MvpAuth.requireReader(actor);
        List<RawRule> rows = jdbc.query("SELECT * FROM eda_association_rule ORDER BY updated_at DESC, id LIMIT 200", this::readRawRule);
        List<RuleView> out = new ArrayList<>();
        for (RawRule row : rows) {
            try {
                BindingView left = mappings.requireBinding(row.leftBindingId);
                BindingView right = mappings.requireBinding(row.rightBindingId);
                if (visibleTo(actor, left, right)) {
                    out.add(toView(row, left, right));
                }
            } catch (ResponseStatusException ignored) {}
        }
        return out;
    }

    public RuleView get(Token actor, String ruleId) {
        MvpAuth.requireReader(actor);
        RawRule row = jdbc.query("SELECT * FROM eda_association_rule WHERE id = ?", this::readRawRule, ruleId)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "rule not found"));
        BindingView left = mappings.requireBinding(row.leftBindingId);
        BindingView right = mappings.requireBinding(row.rightBindingId);
        requireDualAccess(actor, left, right);
        return toView(row, left, right);
    }

    public RuleView evaluateManual(Token actor, String ruleId) {
        if (!actor.roles().contains(Role.OPERATOR) && !actor.roles().contains(Role.SOURCE_ADMIN)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "OPERATOR or SOURCE_ADMIN required");
        }
        RawRule row = jdbc.query("SELECT * FROM eda_association_rule WHERE id = ?", this::readRawRule, ruleId)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "rule not found"));
        BindingView left = mappings.requireBinding(row.leftBindingId);
        BindingView right = mappings.requireBinding(row.rightBindingId);
        requireDualAccess(actor, left, right);
        evaluateInternal(ruleId);
        return get(actor, ruleId);
    }

    @Override
    public void onBindingCommitted(String bindingId) {
        List<String> affected = jdbc.queryForList("""
                SELECT id FROM eda_association_rule
                WHERE active = TRUE AND (left_binding_id = ? OR right_binding_id = ?)
                """, String.class, bindingId, bindingId);
        for (String ruleId : affected) {
            evaluateInternal(ruleId);
        }
    }

    private record BindingEvidence(
            BindingView binding,
            ModelView model,
            long sequence,
            String projectionDigest,
            Projection projection,
            String sourceVersion,
            String mappingDigest,
            String historicalBindingDigest,
            String sourceRevision,
            String coverageDigest,
            Instant capturedAt
    ) {}

    private Optional<BindingEvidence> loadCommittedEvidence(BindingView b, ModelView publishedModel) {
        var cpList = jdbc.query("""
                SELECT last_sequence, projection_digest, projection_hex
                FROM eda_mvp_checkpoint
                WHERE binding_id = ?
                """, (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2), rs.getString(3)}, b.id());
        if (cpList.isEmpty()) return Optional.empty();
        long seq = (Long) cpList.get(0)[0];
        String digest = (String) cpList.get(0)[1];
        String hex = (String) cpList.get(0)[2];
        if (seq <= 0 || digest == null || hex == null || hex.isEmpty()) return Optional.empty();

        var histList = jdbc.query("""
                SELECT source_revision, coverage_digest, captured_at, target_digest, source_version, mapping_digest
                FROM eda_mvp_observation_history
                WHERE binding_id = ? AND sequence_no = ?
                """, (rs, i) -> new Object[]{
                rs.getString(1), rs.getString(2), rs.getObject(3, OffsetDateTime.class),
                rs.getString(4), rs.getString(5), rs.getString(6)
        }, b.id(), seq);
        if (histList.isEmpty()) return Optional.empty();
        String rev = (String) histList.get(0)[0];
        String cov = (String) histList.get(0)[1];
        OffsetDateTime captured = (OffsetDateTime) histList.get(0)[2];
        String histTargetDigest = (String) histList.get(0)[3];
        String histSourceVersion = (String) histList.get(0)[4];
        String histMappingDigest = (String) histList.get(0)[5];
        if (!digest.equals(histTargetDigest)) return Optional.empty();

        // Stamp observation with the actual historical binding digest that produced this checkpoint
        String histBindingDigest = MvpMappingAssemblyService.computeBindingDigest(
                b.id(), histSourceVersion, publishedModel.modelDigest(), histMappingDigest);
        Projection proj = PlatformStoredCodec.decodeProjection(HexFormat.of().parseHex(hex));
        return Optional.of(new BindingEvidence(
                b, publishedModel, seq, digest, proj,
                histSourceVersion, histMappingDigest, histBindingDigest,
                rev, cov, captured.toInstant()
        ));
    }

    private void quarantineRule(String ruleId, String ruleVersion, String vectorDigest,
                                long leftSeq, long rightSeq, String leftDigest, String rightDigest,
                                String reason, int unmatchedLeft, int unmatchedRight, OffsetDateTime nowTs) {
        tx.executeWithoutResult(st -> {
            jdbc.update("DELETE FROM eda_association_edge WHERE rule_id = ?", ruleId);
            upsertSnapshot(ruleId, ruleVersion, vectorDigest, leftSeq, rightSeq,
                    leftDigest, rightDigest, "QUARANTINED", reason, 0, unmatchedLeft, unmatchedRight, nowTs);
        });
    }

    private void evaluateInternal(String ruleId) {
        RawRule row = jdbc.query("SELECT * FROM eda_association_rule WHERE id = ?", this::readRawRule, ruleId)
                .stream().findFirst().orElse(null);
        if (row == null || !row.active) return;

        BindingView leftB = mappings.requireBinding(row.leftBindingId);
        BindingView rightB = mappings.requireBinding(row.rightBindingId);
        OffsetDateTime nowTs = OffsetDateTime.now(ZoneOffset.UTC);
        String zero = "0".repeat(64);

        Optional<DataSourceView> leftDsOpt = dataSources.findPublished(leftB.datasourceId());
        Optional<DataSourceView> rightDsOpt = dataSources.findPublished(rightB.datasourceId());
        Optional<ModelView> leftMOpt = models.findPublished(leftB.modelId());
        Optional<ModelView> rightMOpt = models.findPublished(rightB.modelId());
        if (leftDsOpt.isEmpty() || rightDsOpt.isEmpty() || leftMOpt.isEmpty() || rightMOpt.isEmpty()) {
            quarantineRule(row.id, row.ruleVersion, zero, 0L, 0L, zero, zero,
                    "DEPENDENCY_DISABLED", 0, 0, nowTs);
            return;
        }
        DataSourceView leftDs = leftDsOpt.get();
        DataSourceView rightDs = rightDsOpt.get();
        ModelView leftM = leftMOpt.get();
        ModelView rightM = rightMOpt.get();
        if (!leftB.sourceVersion().equals(leftDs.registrationVersion())
                || !leftB.modelDigest().equals(leftM.modelDigest())
                || !rightB.sourceVersion().equals(rightDs.registrationVersion())
                || !rightB.modelDigest().equals(rightM.modelDigest())) {
            quarantineRule(row.id, row.ruleVersion, zero, 0L, 0L, zero, zero,
                    "BINDING_DRIFT", 0, 0, nowTs);
            return;
        }

        Optional<BindingEvidence> leftEvOpt = loadCommittedEvidence(leftB, leftM);
        Optional<BindingEvidence> rightEvOpt = loadCommittedEvidence(rightB, rightM);

        if (leftEvOpt.isEmpty() || rightEvOpt.isEmpty()) {
            tx.executeWithoutResult(st -> {
                jdbc.update("DELETE FROM eda_association_edge WHERE rule_id = ?", row.id);
                upsertSnapshot(row.id, row.ruleVersion, zero,
                        leftEvOpt.map(BindingEvidence::sequence).orElse(0L),
                        rightEvOpt.map(BindingEvidence::sequence).orElse(0L),
                        leftEvOpt.map(BindingEvidence::projectionDigest).orElse(zero),
                        rightEvOpt.map(BindingEvidence::projectionDigest).orElse(zero),
                        "WAITING_FOR_DATA", "SOURCE_NOT_SYNCED_YET", 0, 0, 0, nowTs);
            });
            return;
        }

        BindingEvidence leftEv = leftEvOpt.get();
        BindingEvidence rightEv = rightEvOpt.get();
        final BusinessAssociation.Model assocModel;
        try {
            assocModel = compileAssociationModel(
                    row.id, leftB, leftM, rightB, rightM, row.pairs,
                    row.cardinality, row.missingPolicy, row.unmatchedPolicy
            );
        } catch (IllegalArgumentException incompatible) {
            quarantineRule(row.id, row.ruleVersion, zero,
                    leftEv.sequence, rightEv.sequence, leftEv.projectionDigest, rightEv.projectionDigest,
                    "SCHEMA_INCOMPATIBLE", leftEv.projection.entries().size(), rightEv.projection.entries().size(), nowTs);
            return;
        }

        Observation leftObs = new Observation(
                new FullReferenceObservation(leftB.datasourceId(), leftB.scopeKey(), leftEv.historicalBindingDigest(),
                        leftEv.sequence, leftEv.sourceRevision, leftEv.projection),
                leftEv.capturedAt, leftEv.coverageDigest, null
        );
        Observation rightObs = new Observation(
                new FullReferenceObservation(rightB.datasourceId(), rightB.scopeKey(), rightEv.historicalBindingDigest(),
                        rightEv.sequence, rightEv.sourceRevision, rightEv.projection),
                rightEv.capturedAt, rightEv.coverageDigest, null
        );
        BusinessAssociation.Vector vector = new BusinessAssociation.Vector(List.of(leftObs, rightObs));

        EvidenceVerifier verifier = new EvidenceVerifier() {
            @Override
            public boolean verifyCoverage(SourceSpec expected, Observation obs) {
                BindingView targetB = expected.sourceId().equals(leftB.datasourceId()) && expected.scope().equals(leftB.scopeKey())
                        ? leftB : rightB;
                Integer matches = jdbc.queryForObject("""
                        SELECT COUNT(*) FROM eda_mvp_observation_history
                        WHERE binding_id = ? AND sequence_no = ? AND coverage_digest = ? AND target_digest = ?
                        """, Integer.class, targetB.id(), obs.data().ordinal(), obs.coverageDigest(),
                        obs.data().sourceProjection().digest());
                return matches != null && matches == 1;
            }

            @Override
            public boolean verifySourceHistory(SourceSpec expected, Observation obs) {
                BindingView targetB = expected.sourceId().equals(leftB.datasourceId()) && expected.scope().equals(leftB.scopeKey())
                        ? leftB : rightB;
                if (!expected.registrationVersion().equals(obs.data().registrationVersion())) {
                    return false;
                }
                Integer matches = jdbc.queryForObject("""
                        SELECT COUNT(*) FROM eda_mvp_observation_history
                        WHERE binding_id = ? AND sequence_no = ?
                          AND source_version = ? AND mapping_digest = ?
                          AND coverage_digest = ? AND target_digest = ?
                        """, Integer.class, targetB.id(), obs.data().ordinal(),
                        targetB.sourceVersion(), targetB.mappingDigest(),
                        obs.coverageDigest(), obs.data().sourceProjection().digest());
                return matches != null && matches == 1;
            }

            @Override
            public boolean verifyCoherentEpoch(BusinessAssociation.Model m, BusinessAssociation.Vector v, String epoch) {
                // Honest async semantics: independent external systems never claim a shared atomic hardware epoch.
                return false;
            }
        };

        Instant trustedNow = Instant.now();
        if (leftEv.capturedAt.isAfter(trustedNow)) trustedNow = leftEv.capturedAt;
        if (rightEv.capturedAt.isAfter(trustedNow)) trustedNow = rightEv.capturedAt;

        Evaluation eval = BusinessAssociation.evaluate(assocModel, vector, null, trustedNow, verifier);
        if (eval instanceof Quarantined q) {
            quarantineRule(row.id, assocModel.version(), q.vectorDigest(),
                    leftEv.sequence, rightEv.sequence, leftEv.projectionDigest, rightEv.projectionDigest,
                    q.reason().name(), leftEv.projection.entries().size(), rightEv.projection.entries().size(), nowTs);
            return;
        }

        List<Association> edges = (eval instanceof Proposal prop)
                ? prop.proposedAdditions()
                : ((Applicable) eval).complete();

        Set<String> matchedLeftIds = new HashSet<>();
        Set<String> matchedRightIds = new HashSet<>();
        for (Association a : edges) {
            matchedLeftIds.add(a.left().key().id());
            matchedRightIds.add(a.right().key().id());
        }
        int unmatchedLeft = Math.max(0, leftEv.projection.entries().size() - matchedLeftIds.size());
        int unmatchedRight = Math.max(0, rightEv.projection.entries().size() - matchedRightIds.size());

        tx.executeWithoutResult(st -> {
            jdbc.update("UPDATE eda_association_rule SET rule_version = ? WHERE id = ?", assocModel.version(), row.id);
            jdbc.update("DELETE FROM eda_association_edge WHERE rule_id = ?", row.id);
            for (Association edge : edges) {
                jdbc.update("""
                        INSERT INTO eda_association_edge(
                            rule_id, edge_id, rule_version,
                            left_model_id, left_source_id, left_scope_key, left_record_id,
                            right_model_id, right_source_id, right_scope_key, right_record_id,
                            evaluated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, row.id, edge.identity(), edge.ruleVersion(),
                        leftB.modelId(), leftB.datasourceId(), leftB.scopeKey(), edge.left().key().id(),
                        rightB.modelId(), rightB.datasourceId(), rightB.scopeKey(), edge.right().key().id(),
                        nowTs);
            }
            upsertSnapshot(row.id, assocModel.version(), eval.vectorDigest(),
                    leftEv.sequence, rightEv.sequence, leftEv.projectionDigest, rightEv.projectionDigest,
                    "ACTIVE", null, edges.size(), unmatchedLeft, unmatchedRight, nowTs);
        });
    }

    private void upsertSnapshot(
            String ruleId, String ruleVersion, String vectorDigest,
            long leftSeq, long rightSeq, String leftDigest, String rightDigest,
            String status, String reason, int matched, int unmatchedLeft, int unmatchedRight,
            OffsetDateTime now
    ) {
        int updated = jdbc.update("""
                UPDATE eda_association_snapshot
                SET rule_version = ?, vector_digest = ?, left_sequence = ?, right_sequence = ?,
                    left_digest = ?, right_digest = ?, status = ?, reason = ?,
                    matched_count = ?, unmatched_left = ?, unmatched_right = ?, evaluated_at = ?
                WHERE rule_id = ?
                """, ruleVersion, vectorDigest, leftSeq, rightSeq, leftDigest, rightDigest,
                status, reason, matched, unmatchedLeft, unmatchedRight, now, ruleId);
        if (updated == 0) {
            jdbc.update("""
                    INSERT INTO eda_association_snapshot(
                        rule_id, rule_version, vector_digest, left_sequence, right_sequence,
                        left_digest, right_digest, status, reason,
                        matched_count, unmatched_left, unmatched_right, evaluated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, ruleId, ruleVersion, vectorDigest, leftSeq, rightSeq, leftDigest, rightDigest,
                    status, reason, matched, unmatchedLeft, unmatchedRight, now);
        }
    }

    private record RawRule(
            String id, String title, String description, String leftBindingId, String rightBindingId,
            Cardinality cardinality, MissingPolicy missingPolicy, UnmatchedPolicy unmatchedPolicy,
            List<FieldPair> pairs, String ruleVersion, int revision, boolean active,
            String updatedBy, OffsetDateTime updatedAt
    ) {}

    private RawRule readRawRule(ResultSet rs, int idx) throws SQLException {
        return new RawRule(
                rs.getString("id"),
                rs.getString("title"),
                rs.getString("description"),
                rs.getString("left_binding_id"),
                rs.getString("right_binding_id"),
                Cardinality.valueOf(rs.getString("cardinality")),
                MissingPolicy.valueOf(rs.getString("missing_policy")),
                UnmatchedPolicy.valueOf(rs.getString("unmatched_policy")),
                decodePairs(rs.getString("field_pairs_json")),
                rs.getString("rule_version"),
                rs.getInt("revision"),
                rs.getBoolean("active"),
                rs.getString("updated_by"),
                rs.getObject("updated_at", OffsetDateTime.class)
        );
    }

    private RuleView toView(RawRule row, BindingView left, BindingView right) {
        SnapshotSummary snap = jdbc.query("""
                SELECT rule_version, vector_digest, left_sequence, right_sequence, left_digest, right_digest,
                       status, reason, matched_count, unmatched_left, unmatched_right, evaluated_at
                FROM eda_association_snapshot
                WHERE rule_id = ?
                """, (rs, i) -> new SnapshotSummary(
                rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4),
                rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                rs.getInt(9), rs.getInt(10), rs.getInt(11), rs.getObject(12, OffsetDateTime.class)
        ), row.id).stream().findFirst().orElse(null);

        return new RuleView(
                row.id, row.title, row.description,
                left.id(), left.datasourceId(), left.scopeKey(), left.modelId(),
                right.id(), right.datasourceId(), right.scopeKey(), right.modelId(),
                row.pairs, row.cardinality, row.missingPolicy, row.unmatchedPolicy,
                row.ruleVersion, row.revision, row.active, row.updatedBy, row.updatedAt, snap
        );
    }

    private String encodePairs(List<FieldPair> pairs) {
        try {
            return mapper.writeValueAsString(pairs);
        } catch (IOException e) {
            throw new IllegalArgumentException("failed to serialize field pairs");
        }
    }

    private List<FieldPair> decodePairs(String json) {
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (IOException e) {
            throw new IllegalStateException("corrupted field pairs json", e);
        }
    }
}
