package com.eda.mvp;

import com.eda.config.ApiSecurityProperties.Token;
import com.eda.mvp.MvpAssociationService.RuleView;
import com.eda.mvp.MvpModelService.FieldDef;
import com.eda.mvp.MvpModelService.ModelView;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@ConditionalOnProperty(prefix = "eda.mvp", name = "enabled", havingValue = "true")
public class MvpDataService {
    private static final int MAX_PAGE_SIZE = 100;
    private static final int SCAN_BATCH_SIZE = 250;

    public record TypedCell(String type, Object value) {}

    public record ModelCatalogEntry(
            String modelId,
            String title,
            String resourceType,
            List<FieldDef> fields,
            int authorizedRecordCount
    ) {}

    public record CanonicalRecordSummary(
            String modelId,
            String sourceId,
            String scopeKey,
            String recordId,
            Map<String, TypedCell> fields,
            long sequenceNo,
            OffsetDateTime updatedAt,
            int linkedCount
    ) {}

    public record LinkedRecordView(
            String ruleId,
            String ruleTitle,
            String direction,
            String linkedModelId,
            String linkedSourceId,
            String linkedScopeKey,
            String linkedRecordId,
            Map<String, TypedCell> fields,
            OffsetDateTime evaluatedAt
    ) {}

    public record CanonicalRecordDetail(
            String modelId,
            String modelTitle,
            String sourceId,
            String scopeKey,
            String containerKey,
            String resourceType,
            String recordId,
            Map<String, TypedCell> fields,
            String sourceVersion,
            String mappingDigest,
            long sequenceNo,
            OffsetDateTime updatedAt,
            List<LinkedRecordView> associations
    ) {}

    public record AssociationEdgeView(
            String edgeId,
            String ruleId,
            String leftModelId,
            String leftSourceId,
            String leftScopeKey,
            String leftRecordId,
            Map<String, TypedCell> leftFields,
            String rightModelId,
            String rightSourceId,
            String rightScopeKey,
            String rightRecordId,
            Map<String, TypedCell> rightFields,
            OffsetDateTime evaluatedAt
    ) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final MvpDataSourceService dataSources;
    private final MvpModelService models;
    private final MvpAssociationService associations;

    public MvpDataService(
            JdbcTemplate jdbc,
            ObjectMapper mapper,
            MvpDataSourceService dataSources,
            MvpModelService models,
            MvpAssociationService associations
    ) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.dataSources = dataSources;
        this.models = models;
        this.associations = associations;
    }

    private static boolean allowsModelTarget(Token actor, String modelId) {
        return actor.grants().stream().anyMatch(g ->
                "*".equals(g.target()) || g.target().equals(modelId));
    }

    private ModelView requireAuthorizedPublishedModel(Token actor, String modelId) {
        if (!allowsModelTarget(actor, modelId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "model not found");
        }
        return models.findPublished(modelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "model not found"));
    }

    private Set<String> publishedModelIdSet() {
        return Set.copyOf(jdbc.queryForList(
                "SELECT id FROM eda_data_model WHERE active_revision IS NOT NULL AND model_digest IS NOT NULL",
                String.class));
    }

    public List<ModelCatalogEntry> listAuthorizedModels(Token actor) {
        MvpAuth.requireObserver(actor);
        Set<String> publishedSources = dataSources.listPublishedIds();
        List<ModelView> published = models.listPublished().stream()
                .filter(m -> allowsModelTarget(actor, m.id()))
                .toList();
        List<ModelCatalogEntry> out = new ArrayList<>(published.size());
        for (ModelView m : published) {
            List<SourceScopeCount> counts = jdbc.query("""
                    SELECT source_id, scope_key, COUNT(*)
                    FROM eda_canonical_record
                    WHERE model_id = ?
                    GROUP BY source_id, scope_key
                    """, (rs, i) -> new SourceScopeCount(rs.getString(1), rs.getString(2), rs.getInt(3)), m.id());
            int total = counts.stream()
                    .filter(c -> publishedSources.contains(c.sourceId()) && actor.allows(c.sourceId(), c.scopeKey(), m.id()))
                    .mapToInt(SourceScopeCount::count)
                    .sum();
            out.add(new ModelCatalogEntry(m.id(), m.title(), m.resourceType(), m.fields(), total));
        }
        return out;
    }

    private record SourceScopeCount(String sourceId, String scopeKey, int count) {}

    public List<CanonicalRecordSummary> queryRecords(
            Token actor,
            String modelId,
            String queryText,
            String afterRecordId,
            int limit
    ) {
        return queryRecords(actor, modelId, queryText, afterRecordId, null, null, limit);
    }

    public List<CanonicalRecordSummary> queryRecords(
            Token actor,
            String modelId,
            String queryText,
            String afterRecordId,
            String afterSourceId,
            String afterScopeKey,
            int limit
    ) {
        MvpAuth.requireObserver(actor);
        requireAuthorizedPublishedModel(actor, modelId);
        int safeLimit = Math.max(1, Math.min(limit, MAX_PAGE_SIZE));
        String q = queryText == null ? "" : queryText.strip().toLowerCase(Locale.ROOT);
        String curRec = afterRecordId == null ? "" : afterRecordId;
        String curSrc = afterSourceId == null ? "" : afterSourceId;
        String curScope = afterScopeKey == null ? "" : afterScopeKey;
        boolean compositeCursor = afterSourceId != null && !afterSourceId.isEmpty()
                && afterScopeKey != null && !afterScopeKey.isEmpty();

        Set<String> publishedSources = dataSources.listPublishedIds();
        if (publishedSources.isEmpty()) return List.of();

        List<String[]> allowedPartitions = jdbc.query("""
                SELECT DISTINCT source_id, scope_key FROM eda_canonical_record WHERE model_id = ?
                """, (rs, i) -> new String[]{rs.getString(1), rs.getString(2)}, modelId)
                .stream()
                .filter(pair -> publishedSources.contains(pair[0]) && actor.allows(pair[0], pair[1], modelId))
                .toList();
        if (allowedPartitions.isEmpty()) return List.of();

        StringBuilder partitionSql = new StringBuilder("(");
        List<Object> partitionArgs = new ArrayList<>(allowedPartitions.size() * 2);
        for (int i = 0; i < allowedPartitions.size(); i++) {
            if (i > 0) partitionSql.append(" OR ");
            partitionSql.append("(source_id = ? AND scope_key = ?)");
            partitionArgs.add(allowedPartitions.get(i)[0]);
            partitionArgs.add(allowedPartitions.get(i)[1]);
        }
        partitionSql.append(")");

        record MatchedRow(RawCanonicalRow row, Map<String, TypedCell> decoded) {}
        List<MatchedRow> matched = new ArrayList<>(safeLimit);

        while (matched.size() < safeLimit) {
            List<Object> args = new ArrayList<>();
            args.add(modelId);
            args.addAll(partitionArgs);
            String cursorClause;
            if (!curRec.isEmpty()) {
                if (compositeCursor) {
                    cursorClause = " AND (record_id > ? OR (record_id = ? AND source_id > ?) OR (record_id = ? AND source_id = ? AND scope_key > ?))";
                    args.add(curRec);
                    args.add(curRec);
                    args.add(curSrc);
                    args.add(curRec);
                    args.add(curSrc);
                    args.add(curScope);
                } else {
                    cursorClause = " AND record_id > ?";
                    args.add(curRec);
                }
            } else {
                cursorClause = "";
            }
            args.add(SCAN_BATCH_SIZE);

            String sql = """
                    SELECT model_id, source_id, scope_key, container_key, resource_type, record_id,
                           fields_json, source_version, mapping_digest, sequence_no, updated_at
                    FROM eda_canonical_record
                    WHERE model_id = ? AND %s%s
                    ORDER BY record_id ASC, source_id ASC, scope_key ASC
                    LIMIT ?
                    """.formatted(partitionSql, cursorClause);

            List<RawCanonicalRow> batch = jdbc.query(sql, this::readCanonicalRow, args.toArray());
            if (batch.isEmpty()) break;

            for (RawCanonicalRow row : batch) {
                Map<String, TypedCell> decoded = decodeFields(row.fieldsJson);
                if (q.isEmpty() || matchesSearchQuery(row.recordId, decoded, q)) {
                    matched.add(new MatchedRow(row, decoded));
                    if (matched.size() >= safeLimit) break;
                }
            }

            if (batch.size() < SCAN_BATCH_SIZE) break;
            RawCanonicalRow last = batch.get(batch.size() - 1);
            curRec = last.recordId;
            curSrc = last.sourceId;
            curScope = last.scopeKey;
            compositeCursor = true;
        }

        if (matched.isEmpty()) return List.of();

        Set<String> publishedModels = publishedModelIdSet();
        Map<RecordKey, Integer> linkCounts = batchCountAuthorizedLinks(
                actor, modelId, matched.stream().map(m -> m.row).toList(), publishedSources, publishedModels);

        List<CanonicalRecordSummary> out = new ArrayList<>(matched.size());
        for (MatchedRow m : matched) {
            int linked = linkCounts.getOrDefault(
                    new RecordKey(m.row.modelId, m.row.sourceId, m.row.scopeKey, m.row.recordId), 0);
            out.add(new CanonicalRecordSummary(
                    m.row.modelId, m.row.sourceId, m.row.scopeKey, m.row.recordId,
                    m.decoded, m.row.sequenceNo, m.row.updatedAt, linked
            ));
        }
        return out;
    }

    private static boolean matchesSearchQuery(String recordId, Map<String, TypedCell> fields, String lowerQuery) {
        if (recordId.toLowerCase(Locale.ROOT).contains(lowerQuery)) return true;
        for (var entry : fields.entrySet()) {
            Object val = entry.getValue() == null ? null : entry.getValue().value();
            if (val != null && val.toString().toLowerCase(Locale.ROOT).contains(lowerQuery)) {
                return true;
            }
        }
        return false;
    }

    private record RecordKey(String modelId, String sourceId, String scopeKey, String recordId) {}

    private Map<RecordKey, Integer> batchCountAuthorizedLinks(
            Token actor,
            String modelId,
            List<RawCanonicalRow> pageRows,
            Set<String> publishedSources,
            Set<String> publishedModels
    ) {
        List<String> distinctRecordIds = pageRows.stream().map(RawCanonicalRow::recordId).distinct().toList();
        if (distinctRecordIds.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(distinctRecordIds.size(), "?"));
        Map<RecordKey, Integer> counts = new HashMap<>();

        List<Object> params = new ArrayList<>(distinctRecordIds.size() + 1);
        params.add(modelId);
        params.addAll(distinctRecordIds);

        // Outbound active edges
        jdbc.query("""
                SELECT e.left_source_id, e.left_scope_key, e.left_record_id,
                       e.right_model_id, e.right_source_id, e.right_scope_key
                FROM eda_association_edge e
                JOIN eda_association_rule ar ON ar.id = e.rule_id AND ar.active = TRUE
                WHERE e.left_model_id = ? AND e.left_record_id IN (%s)
                """.formatted(placeholders), (RowCallbackHandler) rs -> {
            String rm = rs.getString(4), rsId = rs.getString(5), rScope = rs.getString(6);
            if (publishedModels.contains(rm) && publishedSources.contains(rsId) && actor.allows(rsId, rScope, rm)) {
                RecordKey key = new RecordKey(modelId, rs.getString(1), rs.getString(2), rs.getString(3));
                counts.merge(key, 1, Integer::sum);
            }
        }, params.toArray());

        // Inbound active edges
        jdbc.query("""
                SELECT e.right_source_id, e.right_scope_key, e.right_record_id,
                       e.left_model_id, e.left_source_id, e.left_scope_key
                FROM eda_association_edge e
                JOIN eda_association_rule ar ON ar.id = e.rule_id AND ar.active = TRUE
                WHERE e.right_model_id = ? AND e.right_record_id IN (%s)
                """.formatted(placeholders), (RowCallbackHandler) rs -> {
            String lm = rs.getString(4), lsId = rs.getString(5), lScope = rs.getString(6);
            if (publishedModels.contains(lm) && publishedSources.contains(lsId) && actor.allows(lsId, lScope, lm)) {
                RecordKey key = new RecordKey(modelId, rs.getString(1), rs.getString(2), rs.getString(3));
                counts.merge(key, 1, Integer::sum);
            }
        }, params.toArray());

        return counts;
    }

    public CanonicalRecordDetail getRecordDetail(
            Token actor,
            String modelId,
            String recordId,
            String sourceId,
            String scopeKey
    ) {
        MvpAuth.requireObserver(actor);
        if (recordId == null || recordId.isBlank()) {
            throw new IllegalArgumentException("recordId required");
        }
        ModelView model = requireAuthorizedPublishedModel(actor, modelId);
        Set<String> publishedSources = dataSources.listPublishedIds();

        List<RawCanonicalRow> candidates;
        if (sourceId != null && !sourceId.isBlank() && scopeKey != null && !scopeKey.isBlank()) {
            candidates = jdbc.query("""
                    SELECT model_id, source_id, scope_key, container_key, resource_type, record_id,
                           fields_json, source_version, mapping_digest, sequence_no, updated_at
                    FROM eda_canonical_record
                    WHERE model_id = ? AND source_id = ? AND scope_key = ? AND record_id = ?
                    """, this::readCanonicalRow, modelId, sourceId, scopeKey, recordId);
        } else {
            candidates = jdbc.query("""
                    SELECT model_id, source_id, scope_key, container_key, resource_type, record_id,
                           fields_json, source_version, mapping_digest, sequence_no, updated_at
                    FROM eda_canonical_record
                    WHERE model_id = ? AND record_id = ?
                    ORDER BY updated_at DESC, source_id ASC, scope_key ASC
                    """, this::readCanonicalRow, modelId, recordId);
        }

        RawCanonicalRow row = candidates.stream()
                .filter(c -> publishedSources.contains(c.sourceId) && actor.allows(c.sourceId, c.scopeKey, c.modelId))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "record not found"));

        Set<String> publishedModels = publishedModelIdSet();
        List<LinkedRecordView> links = loadAuthorizedLinks(
                actor, row.modelId, row.sourceId, row.scopeKey, row.recordId, publishedSources, publishedModels);
        return new CanonicalRecordDetail(
                row.modelId, model.title(), row.sourceId, row.scopeKey, row.containerKey,
                row.resourceType, row.recordId, decodeFields(row.fieldsJson),
                row.sourceVersion, row.mappingDigest, row.sequenceNo, row.updatedAt, links
        );
    }

    public List<AssociationEdgeView> listRuleEdges(Token actor, String ruleId, int limit) {
        MvpAuth.requireObserver(actor);
        RuleView rule = associations.get(actor, ruleId); // enforces dual-side route authorization!
        if (!rule.active()) return List.of();
        if (dataSources.findPublished(rule.leftDatasourceId()).isEmpty()
                || dataSources.findPublished(rule.rightDatasourceId()).isEmpty()
                || models.findPublished(rule.leftModelId()).isEmpty()
                || models.findPublished(rule.rightModelId()).isEmpty()) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, MAX_PAGE_SIZE));

        return jdbc.query("""
                SELECT e.edge_id, e.rule_id,
                       e.left_model_id, e.left_source_id, e.left_scope_key, e.left_record_id, l.fields_json,
                       e.right_model_id, e.right_source_id, e.right_scope_key, e.right_record_id, r.fields_json,
                       e.evaluated_at
                FROM eda_association_edge e
                LEFT JOIN eda_canonical_record l
                  ON l.model_id = e.left_model_id AND l.source_id = e.left_source_id
                 AND l.scope_key = e.left_scope_key AND l.record_id = e.left_record_id
                LEFT JOIN eda_canonical_record r
                  ON r.model_id = e.right_model_id AND r.source_id = e.right_source_id
                 AND r.scope_key = e.right_scope_key AND r.record_id = e.right_record_id
                WHERE e.rule_id = ?
                ORDER BY e.left_record_id ASC, e.right_record_id ASC
                LIMIT ?
                """, (rs, i) -> new AssociationEdgeView(
                rs.getString(1), rs.getString(2),
                rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                decodeFields(rs.getString(7)),
                rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11),
                decodeFields(rs.getString(12)),
                rs.getObject(13, OffsetDateTime.class)
        ), rule.id(), safeLimit);
    }

    private List<LinkedRecordView> loadAuthorizedLinks(
            Token actor,
            String modelId,
            String sourceId,
            String scopeKey,
            String recordId,
            Set<String> publishedSources,
            Set<String> publishedModels
    ) {
        List<LinkedRecordView> out = new ArrayList<>();
        // Outbound edges (left -> right)
        jdbc.query("""
                SELECT e.rule_id, ar.title, e.right_model_id, e.right_source_id, e.right_scope_key,
                       e.right_record_id, cr.fields_json, e.evaluated_at
                FROM eda_association_edge e
                JOIN eda_association_rule ar ON ar.id = e.rule_id AND ar.active = TRUE
                LEFT JOIN eda_canonical_record cr
                  ON cr.model_id = e.right_model_id AND cr.source_id = e.right_source_id
                 AND cr.scope_key = e.right_scope_key AND cr.record_id = e.right_record_id
                WHERE e.left_model_id = ? AND e.left_source_id = ? AND e.left_scope_key = ? AND e.left_record_id = ?
                ORDER BY e.right_record_id ASC
                LIMIT 100
                """, (RowCallbackHandler) rs -> {
            String rm = rs.getString(3), rsId = rs.getString(4), rScope = rs.getString(5);
            // Enforce dual-side authorization & published lifecycle on opposite side
            if (publishedModels.contains(rm) && publishedSources.contains(rsId) && actor.allows(rsId, rScope, rm)) {
                out.add(new LinkedRecordView(
                        rs.getString(1), rs.getString(2), "OUTBOUND",
                        rm, rsId, rScope, rs.getString(6),
                        decodeFields(rs.getString(7)), rs.getObject(8, OffsetDateTime.class)
                ));
            }
        }, modelId, sourceId, scopeKey, recordId);

        // Inbound edges (right <- left)
        jdbc.query("""
                SELECT e.rule_id, ar.title, e.left_model_id, e.left_source_id, e.left_scope_key,
                       e.left_record_id, cr.fields_json, e.evaluated_at
                FROM eda_association_edge e
                JOIN eda_association_rule ar ON ar.id = e.rule_id AND ar.active = TRUE
                LEFT JOIN eda_canonical_record cr
                  ON cr.model_id = e.left_model_id AND cr.source_id = e.left_source_id
                 AND cr.scope_key = e.left_scope_key AND cr.record_id = e.left_record_id
                WHERE e.right_model_id = ? AND e.right_source_id = ? AND e.right_scope_key = ? AND e.right_record_id = ?
                ORDER BY e.left_record_id ASC
                LIMIT 100
                """, (RowCallbackHandler) rs -> {
            String lm = rs.getString(3), lsId = rs.getString(4), lScope = rs.getString(5);
            if (publishedModels.contains(lm) && publishedSources.contains(lsId) && actor.allows(lsId, lScope, lm)) {
                out.add(new LinkedRecordView(
                        rs.getString(1), rs.getString(2), "INBOUND",
                        lm, lsId, lScope, rs.getString(6),
                        decodeFields(rs.getString(7)), rs.getObject(8, OffsetDateTime.class)
                ));
            }
        }, modelId, sourceId, scopeKey, recordId);

        return out;
    }

    private record RawCanonicalRow(
            String modelId, String sourceId, String scopeKey, String containerKey,
            String resourceType, String recordId, String fieldsJson,
            String sourceVersion, String mappingDigest, long sequenceNo, OffsetDateTime updatedAt
    ) {}

    private RawCanonicalRow readCanonicalRow(ResultSet rs, int idx) throws SQLException {
        return new RawCanonicalRow(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getString(7),
                rs.getString(8), rs.getString(9), rs.getLong(10),
                rs.getObject(11, OffsetDateTime.class)
        );
    }

    private Map<String, TypedCell> decodeFields(String json) {
        if (json == null || json.isEmpty()) return Map.of();
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (IOException e) {
            throw new IllegalStateException("corrupted canonical record fields", e);
        }
    }
}
