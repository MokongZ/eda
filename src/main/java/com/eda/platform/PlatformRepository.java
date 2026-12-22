package com.eda.platform;

import com.eda.platform.PlatformModels.Batch;
import com.eda.platform.PlatformModels.Decision;
import com.eda.platform.PlatformModels.Entity;
import com.eda.platform.PlatformModels.Instance;
import com.eda.platform.PlatformModels.QualityIssue;
import com.eda.platform.PlatformModels.Receipt;
import com.eda.platform.PlatformModels.RelationRule;
import com.eda.platform.PlatformModels.RelationView;
import com.eda.platform.PlatformModels.RuleDefinition;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class PlatformRepository {

    private final JdbcTemplate jdbc;

    public PlatformRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private final RowMapper<Instance> instanceMapper =
            (rs, n) ->
                    new Instance(
                            rs.getLong("id"),
                            rs.getString("instance_key"),
                            rs.getString("project_code"),
                            rs.getString("connector_type"),
                            rs.getString("base_url"),
                            rs.getString("scope_key"),
                            rs.getString("stream_key"),
                            rs.getBoolean("enabled"),
                            toInstant(rs.getTimestamp("created_at")));

    private final RowMapper<Batch> batchMapper =
            (rs, n) ->
                    new Batch(
                            rs.getLong("id"),
                            rs.getString("project_code"),
                            rs.getString("instance_key"),
                            rs.getString("scope_key"),
                            rs.getString("stream_key"),
                            rs.getString("batch_key"),
                            rs.getString("kind"),
                            rs.getString("channel"),
                            rs.getString("window_version"),
                            rs.getLong("declared_count"),
                            rs.getLong("valid_count"),
                            rs.getLong("issue_count"),
                            rs.getBoolean("complete"),
                            rs.getString("digest"),
                            rs.getString("status"),
                            rs.getString("error_message"),
                            toInstant(rs.getTimestamp("created_at")));

    private final RowMapper<Receipt> receiptMapper =
            (rs, n) ->
                    new Receipt(
                            rs.getLong("id"),
                            rs.getString("project_code"),
                            rs.getString("instance_key"),
                            rs.getString("scope_key"),
                            rs.getString("stream_key"),
                            rs.getString("event_id"),
                            rs.getObject("revision") == null ? null : rs.getLong("revision"),
                            rs.getString("digest"),
                            rs.getString("outcome"),
                            rs.getObject("batch_id") == null ? null : rs.getLong("batch_id"),
                            rs.getString("message"),
                            toInstant(rs.getTimestamp("created_at")));

    private final RowMapper<Entity> entityMapper =
            (rs, n) ->
                    new Entity(
                            rs.getLong("id"),
                            rs.getString("project_code"),
                            rs.getString("entity_type"),
                            rs.getString("instance_key"),
                            rs.getString("scope_key"),
                            rs.getString("stream_key"),
                            rs.getString("container_key"),
                            rs.getString("external_id"),
                            rs.getString("code"),
                            rs.getString("title"),
                            rs.getString("req_ref"),
                            rs.getString("status"),
                            rs.getObject("source_revision") == null ? null : rs.getLong("source_revision"),
                            rs.getString("source_version"),
                            rs.getObject("batch_id") == null ? null : rs.getLong("batch_id"),
                            rs.getString("raw_json"),
                            rs.getString("mapped_json"),
                            rs.getBoolean("deleted"),
                            rs.getInt("version_seq"),
                            toInstant(rs.getTimestamp("updated_at")));

    private final RowMapper<QualityIssue> issueMapper =
            (rs, n) ->
                    new QualityIssue(
                            rs.getLong("id"),
                            rs.getString("project_code"),
                            rs.getObject("batch_id") == null ? null : rs.getLong("batch_id"),
                            rs.getString("instance_key"),
                            rs.getString("record_ref"),
                            rs.getString("field_path"),
                            rs.getString("expected_type"),
                            rs.getString("actual_value"),
                            rs.getString("reason"),
                            rs.getString("status"),
                            rs.getString("raw_json"),
                            toInstant(rs.getTimestamp("created_at")));

    private final RowMapper<RelationRule> ruleMapper =
            (rs, n) ->
                    new RelationRule(
                            rs.getLong("id"),
                            rs.getString("project_code"),
                            rs.getString("rule_key"),
                            rs.getString("name"),
                            rs.getString("from_type"),
                            rs.getString("to_type"),
                            rs.getString("relation_type"),
                            rs.getString("cardinality"),
                            rs.getString("match_from_field"),
                            rs.getString("match_to_field"),
                            rs.getString("version"),
                            rs.getBoolean("active"));

    private final RowMapper<Decision> decisionMapper =
            (rs, n) ->
                    new Decision(
                            rs.getLong("id"),
                            rs.getString("project_code"),
                            rs.getString("relation_type"),
                            rs.getLong("to_entity_id"),
                            rs.getLong("from_entity_id"),
                            rs.getString("decision"),
                            rs.getString("actor"),
                            rs.getString("reason"),
                            rs.getBoolean("active"),
                            toInstant(rs.getTimestamp("created_at")));

    private final RowMapper<RelationView> relationViewMapper =
            (rs, n) ->
                    new RelationView(
                            rs.getLong("id"),
                            rs.getString("project_code"),
                            rs.getString("relation_type"),
                            rs.getLong("from_entity_id"),
                            rs.getString("from_external_id"),
                            rs.getString("from_code"),
                            rs.getString("from_title"),
                            rs.getLong("to_entity_id"),
                            rs.getString("to_external_id"),
                            rs.getString("to_req_ref"),
                            rs.getString("to_status"),
                            rs.getString("origin"),
                            rs.getString("rule_key"),
                            rs.getString("rule_version"),
                            rs.getBoolean("active"),
                            toInstant(rs.getTimestamp("created_at")),
                            toInstant(rs.getTimestamp("expired_at")));

    private long insertReturningId(String sql, Object... args) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(
                con -> {
                    PreparedStatement ps = con.prepareStatement(sql, new String[] {"id"});
                    for (int i = 0; i < args.length; i++) {
                        Object arg = args[i];
                        if (arg == null) {
                            ps.setNull(i + 1, Types.NULL);
                        } else if (arg instanceof Timestamp ts) {
                            ps.setTimestamp(i + 1, ts);
                        } else {
                            ps.setObject(i + 1, arg);
                        }
                    }
                    return ps;
                },
                kh);
        Number key = kh.getKey();
        if (key == null) {
            throw new IllegalStateException("failed to retrieve generated id");
        }
        return key.longValue();
    }

    // ---- Instances ----

    public Optional<Instance> findInstance(String projectCode, String instanceKey) {
        List<Instance> list =
                jdbc.query(
                        "SELECT * FROM eda_instance WHERE project_code = ? AND instance_key = ?",
                        instanceMapper,
                        projectCode,
                        instanceKey);
        return list.stream().findFirst();
    }

    public List<Instance> listInstances(String projectCode) {
        if (projectCode == null || projectCode.isBlank()) {
            return jdbc.query("SELECT * FROM eda_instance ORDER BY id", instanceMapper);
        }
        return jdbc.query(
                "SELECT * FROM eda_instance WHERE project_code = ? ORDER BY id",
                instanceMapper,
                projectCode);
    }

    public Instance createInstance(PlatformModels.CreateInstanceReq req) {
        long id =
                insertReturningId(
                        "INSERT INTO eda_instance (instance_key, project_code, connector_type, base_url, scope_key, stream_key, enabled) VALUES (?,?,?,?,?,?,TRUE)",
                        req.instanceKey(),
                        req.projectCode(),
                        req.connectorType(),
                        req.baseUrl(),
                        req.scopeKey(),
                        req.streamKey());
        return jdbc.queryForObject("SELECT * FROM eda_instance WHERE id = ?", instanceMapper, id);
    }

    // ---- Batches ----

    public long insertBatch(
            String projectCode,
            String instanceKey,
            String scopeKey,
            String streamKey,
            String batchKey,
            String kind,
            String channel,
            String windowVersion,
            long declaredCount,
            long validCount,
            long issueCount,
            boolean complete,
            String digest,
            String status,
            String errorMessage) {
        return insertReturningId(
                "INSERT INTO eda_batch (project_code, instance_key, scope_key, stream_key, batch_key, kind, channel, window_version, declared_count, valid_count, issue_count, complete, digest, status, error_message) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                projectCode,
                instanceKey,
                scopeKey,
                streamKey,
                batchKey,
                kind,
                channel,
                windowVersion,
                declaredCount,
                validCount,
                issueCount,
                complete,
                digest,
                status,
                errorMessage);
    }

    public void updateBatchStatus(long id, long validCount, long issueCount, String status, String errorMessage) {
        jdbc.update(
                "UPDATE eda_batch SET valid_count=?, issue_count=?, status=?, error_message=? WHERE id=?",
                validCount,
                issueCount,
                status,
                errorMessage,
                id);
    }

    public Optional<Batch> findBatch(long id) {
        List<Batch> list = jdbc.query("SELECT * FROM eda_batch WHERE id = ?", batchMapper, id);
        return list.stream().findFirst();
    }

    public List<Batch> listBatches(String projectCode) {
        return jdbc.query(
                "SELECT * FROM eda_batch WHERE project_code = ? ORDER BY id DESC LIMIT 100",
                batchMapper,
                projectCode);
    }

    // ---- Receipts ----

    public Optional<Receipt> findReceipt(
            String projectCode, String instanceKey, String scopeKey, String streamKey, String eventId) {
        List<Receipt> list =
                jdbc.query(
                        "SELECT * FROM eda_receipt WHERE project_code = ? AND instance_key = ? AND scope_key = ? AND stream_key = ? AND event_id = ?",
                        receiptMapper,
                        projectCode,
                        instanceKey,
                        scopeKey,
                        streamKey,
                        eventId);
        return list.stream().findFirst();
    }

    public long insertReceipt(
            String projectCode,
            String instanceKey,
            String scopeKey,
            String streamKey,
            String eventId,
            Long revision,
            String digest,
            String outcome,
            Long batchId,
            String message) {
        return insertReturningId(
                "INSERT INTO eda_receipt (project_code, instance_key, scope_key, stream_key, event_id, revision, digest, outcome, batch_id, message) VALUES (?,?,?,?,?,?,?,?,?,?)",
                projectCode,
                instanceKey,
                scopeKey,
                streamKey,
                eventId,
                revision,
                digest,
                outcome,
                batchId,
                message);
    }

    public List<Receipt> listReceipts(String projectCode) {
        return jdbc.query(
                "SELECT * FROM eda_receipt WHERE project_code = ? ORDER BY id DESC LIMIT 200",
                receiptMapper,
                projectCode);
    }

    // ---- Entities ----

    public Optional<Entity> findEntity(long id) {
        List<Entity> list = jdbc.query("SELECT * FROM eda_entity WHERE id = ?", entityMapper, id);
        return list.stream().findFirst();
    }

    public Optional<Entity> findEntityByIdentity(
            String projectCode,
            String instanceKey,
            String scopeKey,
            String streamKey,
            String containerKey,
            String externalId) {
        List<Entity> list =
                jdbc.query(
                        "SELECT * FROM eda_entity WHERE project_code = ? AND instance_key = ? AND scope_key = ? AND stream_key = ? AND container_key = ? AND external_id = ?",
                        entityMapper,
                        projectCode,
                        instanceKey,
                        scopeKey,
                        streamKey,
                        containerKey,
                        externalId);
        return list.stream().findFirst();
    }

    public long upsertEntity(
            String projectCode,
            String entityType,
            String instanceKey,
            String scopeKey,
            String streamKey,
            String containerKey,
            String externalId,
            String code,
            String title,
            String reqRef,
            String status,
            Long sourceRevision,
            String sourceVersion,
            Long batchId,
            String rawJson,
            String mappedJson) {
        Optional<Entity> existing =
                findEntityByIdentity(
                        projectCode, instanceKey, scopeKey, streamKey, containerKey, externalId);
        if (existing.isPresent()) {
            Entity e = existing.get();
            jdbc.update(
                    "UPDATE eda_entity SET code=?, title=?, req_ref=?, status=?, source_revision=?, source_version=?, batch_id=?, raw_json=?, mapped_json=?, deleted=FALSE, version_seq=version_seq+1, updated_at=now() WHERE id=?",
                    code,
                    title,
                    reqRef,
                    status,
                    sourceRevision,
                    sourceVersion,
                    batchId,
                    rawJson,
                    mappedJson,
                    e.id());
            return e.id();
        }
        return insertReturningId(
                "INSERT INTO eda_entity (project_code, entity_type, instance_key, scope_key, stream_key, container_key, external_id, code, title, req_ref, status, source_revision, source_version, batch_id, raw_json, mapped_json, deleted, version_seq) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,FALSE,1)",
                projectCode,
                entityType,
                instanceKey,
                scopeKey,
                streamKey,
                containerKey,
                externalId,
                code,
                title,
                reqRef,
                status,
                sourceRevision,
                sourceVersion,
                batchId,
                rawJson,
                mappedJson);
    }

    public List<Entity> listEntities(String projectCode, String entityType) {
        if (entityType == null || entityType.isBlank()) {
            return jdbc.query(
                    "SELECT * FROM eda_entity WHERE project_code = ? ORDER BY entity_type, external_id, id",
                    entityMapper,
                    projectCode);
        }
        return jdbc.query(
                "SELECT * FROM eda_entity WHERE project_code = ? AND entity_type = ? ORDER BY external_id, id",
                entityMapper,
                projectCode,
                entityType);
    }

    // ---- Quality Issues ----

    public void insertIssue(
            String projectCode,
            Long batchId,
            String instanceKey,
            String recordRef,
            String fieldPath,
            String expectedType,
            String actualValue,
            String reason,
            String rawJson) {
        jdbc.update(
                "INSERT INTO eda_quality_issue (project_code, batch_id, instance_key, record_ref, field_path, expected_type, actual_value, reason, status, raw_json) VALUES (?,?,?,?,?,?,?,?, 'OPEN', ?)",
                projectCode,
                batchId,
                instanceKey,
                recordRef,
                fieldPath,
                expectedType,
                actualValue,
                reason,
                rawJson);
    }

    public List<QualityIssue> listIssues(String projectCode) {
        return jdbc.query(
                "SELECT * FROM eda_quality_issue WHERE project_code = ? ORDER BY id DESC LIMIT 200",
                issueMapper,
                projectCode);
    }

    public void resolveIssuesForRecord(String projectCode, String instanceKey, String recordRef) {
        jdbc.update(
                "UPDATE eda_quality_issue SET status='RESOLVED' WHERE project_code=? AND instance_key=? AND record_ref=? AND status='OPEN'",
                projectCode,
                instanceKey,
                recordRef);
    }

    // ---- Rules ----

    public List<RelationRule> listActiveRules(String projectCode) {
        return jdbc.query(
                "SELECT * FROM eda_relation_rule WHERE project_code = ? AND active = TRUE ORDER BY id",
                ruleMapper,
                projectCode);
    }

    public void ensureDefaultRule(String projectCode) {
        Integer count =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM eda_relation_rule WHERE project_code = ? AND rule_key = 'req-by-task'",
                        Integer.class,
                        projectCode);
        if (count == null || count == 0) {
            jdbc.update(
                    "INSERT INTO eda_relation_rule (project_code, rule_key, name, from_type, to_type, relation_type, cardinality, match_from_field, match_to_field, version, active) VALUES (?,?,?,?,?,?,?,?,?,?,TRUE)",
                    projectCode,
                    "req-by-task",
                    "需求由任务实现",
                    "REQUIREMENT",
                    "TASK",
                    "IMPLEMENTED_BY",
                    "1:N",
                    "code",
                    "reqRef",
                    "v1");
        }
    }

    // ---- Decisions ----

    public List<Decision> listActiveDecisions(String projectCode) {
        return jdbc.query(
                "SELECT * FROM eda_relation_decision WHERE project_code = ? AND active = TRUE ORDER BY id",
                decisionMapper,
                projectCode);
    }

    public List<Decision> listDecisionsForTask(String projectCode, long toEntityId) {
        return jdbc.query(
                "SELECT * FROM eda_relation_decision WHERE project_code = ? AND to_entity_id = ? ORDER BY id DESC",
                decisionMapper,
                projectCode,
                toEntityId);
    }

    public long insertDecision(
            String projectCode,
            String relationType,
            long toEntityId,
            long fromEntityId,
            String decision,
            String actor,
            String reason) {
        return insertReturningId(
                "INSERT INTO eda_relation_decision (project_code, relation_type, to_entity_id, from_entity_id, decision, actor, reason, active) VALUES (?,?,?,?,?,?,?,TRUE)",
                projectCode,
                relationType,
                toEntityId,
                fromEntityId,
                decision,
                actor,
                reason);
    }

    public int revokeDecision(long id) {
        return jdbc.update("UPDATE eda_relation_decision SET active = FALSE WHERE id = ? AND active = TRUE", id);
    }

    public Optional<Decision> findDecision(long id) {
        List<Decision> list =
                jdbc.query("SELECT * FROM eda_relation_decision WHERE id = ?", decisionMapper, id);
        return list.stream().findFirst();
    }

    // ---- Relations ----

    public void upsertActiveRelation(
            String projectCode,
            String relationType,
            long fromEntityId,
            long toEntityId,
            String origin,
            String ruleKey,
            String ruleVersion) {
        Integer exists =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM eda_relation WHERE project_code=? AND relation_type=? AND from_entity_id=? AND to_entity_id=?",
                        Integer.class,
                        projectCode,
                        relationType,
                        fromEntityId,
                        toEntityId);
        if (exists != null && exists > 0) {
            jdbc.update(
                    "UPDATE eda_relation SET origin=?, rule_key=?, rule_version=?, active=TRUE, expired_at=NULL WHERE project_code=? AND relation_type=? AND from_entity_id=? AND to_entity_id=?",
                    origin,
                    ruleKey,
                    ruleVersion,
                    projectCode,
                    relationType,
                    fromEntityId,
                    toEntityId);
        } else {
            jdbc.update(
                    "INSERT INTO eda_relation (project_code, relation_type, from_entity_id, to_entity_id, origin, rule_key, rule_version, active) VALUES (?,?,?,?,?,?,?,TRUE)",
                    projectCode,
                    relationType,
                    fromEntityId,
                    toEntityId,
                    origin,
                    ruleKey,
                    ruleVersion);
        }
    }

    public void expireOtherRelationsForTask(
            String projectCode, String relationType, long toEntityId, Long keepFromEntityId) {
        if (keepFromEntityId == null) {
            jdbc.update(
                    "UPDATE eda_relation SET active=FALSE, expired_at=now() WHERE project_code=? AND relation_type=? AND to_entity_id=? AND active=TRUE",
                    projectCode,
                    relationType,
                    toEntityId);
        } else {
            jdbc.update(
                    "UPDATE eda_relation SET active=FALSE, expired_at=now() WHERE project_code=? AND relation_type=? AND to_entity_id=? AND from_entity_id<>? AND active=TRUE",
                    projectCode,
                    relationType,
                    toEntityId,
                    keepFromEntityId);
        }
    }

    private static final String RELATION_VIEW_SQL =
            """
            SELECT r.*,
                   f.external_id AS from_external_id, f.code AS from_code, f.title AS from_title,
                   t.external_id AS to_external_id, t.req_ref AS to_req_ref, t.status AS to_status
            FROM eda_relation r
            JOIN eda_entity f ON f.id = r.from_entity_id
            JOIN eda_entity t ON t.id = r.to_entity_id
            """;

    public List<RelationView> listRelations(String projectCode, boolean includeExpired) {
        String sql =
                RELATION_VIEW_SQL
                        + " WHERE r.project_code = ?"
                        + (includeExpired ? "" : " AND r.active = TRUE")
                        + " ORDER BY r.active DESC, r.id DESC";
        return jdbc.query(sql, relationViewMapper, projectCode);
    }

    public List<RelationView> listOutgoing(long fromEntityId) {
        return jdbc.query(
                RELATION_VIEW_SQL + " WHERE r.from_entity_id = ? ORDER BY r.active DESC, r.id DESC",
                relationViewMapper,
                fromEntityId);
    }

    public List<RelationView> listIncoming(long toEntityId) {
        return jdbc.query(
                RELATION_VIEW_SQL + " WHERE r.to_entity_id = ? ORDER BY r.active DESC, r.id DESC",
                relationViewMapper,
                toEntityId);
    }

    private final RowMapper<RuleDefinition> ruleDefMapper =
            (rs, n) ->
                    new RuleDefinition(
                            rs.getLong("id"),
                            rs.getString("project_code"),
                            rs.getString("kind"),
                            rs.getString("rule_key"),
                            rs.getInt("version_no"),
                            rs.getString("version_label"),
                            rs.getString("status"),
                            rs.getBoolean("active"),
                            rs.getString("body_json"),
                            rs.getString("digest"),
                            rs.getString("based_on_version"),
                            rs.getString("published_by"),
                            rs.getString("note"),
                            toInstant(rs.getTimestamp("created_at")),
                            toInstant(rs.getTimestamp("published_at")));

    // ---- Versioned low-code rule definitions ----

    public List<RuleDefinition> listRuleDefs(String projectCode, String kind, String ruleKey) {
        if (kind != null && !kind.isBlank() && ruleKey != null && !ruleKey.isBlank()) {
            return jdbc.query(
                    "SELECT * FROM eda_rule_definition WHERE project_code=? AND kind=? AND rule_key=? ORDER BY version_no DESC",
                    ruleDefMapper,
                    projectCode,
                    kind,
                    ruleKey);
        }
        return jdbc.query(
                "SELECT * FROM eda_rule_definition WHERE project_code=? ORDER BY kind, rule_key, version_no DESC",
                ruleDefMapper,
                projectCode);
    }

    public Optional<RuleDefinition> findActiveRuleDef(String projectCode, String kind, String ruleKey) {
        List<RuleDefinition> list =
                jdbc.query(
                        "SELECT * FROM eda_rule_definition WHERE project_code=? AND kind=? AND rule_key=? AND active=TRUE LIMIT 1",
                        ruleDefMapper,
                        projectCode,
                        kind,
                        ruleKey);
        return list.stream().findFirst();
    }

    public Optional<RuleDefinition> findRuleDefById(long id) {
        List<RuleDefinition> list =
                jdbc.query("SELECT * FROM eda_rule_definition WHERE id=?", ruleDefMapper, id);
        return list.stream().findFirst();
    }

    public Optional<RuleDefinition> findRuleDefByVersion(
            String projectCode, String kind, String ruleKey, String versionLabel) {
        List<RuleDefinition> list =
                jdbc.query(
                        "SELECT * FROM eda_rule_definition WHERE project_code=? AND kind=? AND rule_key=? AND version_label=?",
                        ruleDefMapper,
                        projectCode,
                        kind,
                        ruleKey,
                        versionLabel);
        return list.stream().findFirst();
    }

    public int nextRuleVersionNo(String projectCode, String kind, String ruleKey) {
        Integer max =
                jdbc.queryForObject(
                        "SELECT COALESCE(MAX(version_no), 0) FROM eda_rule_definition WHERE project_code=? AND kind=? AND rule_key=?",
                        Integer.class,
                        projectCode,
                        kind,
                        ruleKey);
        return (max == null ? 0 : max) + 1;
    }

    public long insertRuleDef(
            String projectCode,
            String kind,
            String ruleKey,
            int versionNo,
            String versionLabel,
            String status,
            boolean active,
            String bodyJson,
            String digest,
            String basedOnVersion,
            String publishedBy,
            String note) {
        Timestamp publishedAt = "PUBLISHED".equals(status) ? Timestamp.from(Instant.now()) : null;
        return insertReturningId(
                "INSERT INTO eda_rule_definition (project_code, kind, rule_key, version_no, version_label, status, active, body_json, digest, based_on_version, published_by, note, published_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                projectCode,
                kind,
                ruleKey,
                versionNo,
                versionLabel,
                status,
                active,
                bodyJson,
                digest,
                basedOnVersion,
                publishedBy,
                note,
                publishedAt);
    }

    public void updateDraftRuleDef(long id, String bodyJson, String digest, String note) {
        jdbc.update(
                "UPDATE eda_rule_definition SET body_json=?, digest=?, note=? WHERE id=? AND status='DRAFT'",
                bodyJson,
                digest,
                note,
                id);
    }

    public void activateRuleDef(String projectCode, String kind, String ruleKey, long id, String actor, String note) {
        jdbc.update(
                "UPDATE eda_rule_definition SET active=FALSE WHERE project_code=? AND kind=? AND rule_key=? AND active=TRUE",
                projectCode,
                kind,
                ruleKey);
        jdbc.update(
                "UPDATE eda_rule_definition SET status='PUBLISHED', active=TRUE, published_by=?, note=COALESCE(?, note), published_at=now() WHERE id=?",
                actor,
                note,
                id);
    }

    /** Ensure statement import is retained cleanly if needed in future extensions. */
    void noopCheck() {
        assert Statement.RETURN_GENERATED_KEYS > 0;
    }
}
