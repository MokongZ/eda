package com.eda.mvp;

import com.eda.config.ApiSecurityProperties.Token;
import com.eda.control.ExecutionPort.Route;
import com.eda.control.PipelineCenter;
import com.eda.delivery.protocol.PlatformWireV2.Key;
import com.eda.delivery.protocol.PlatformWireV2.ProjectionPayload;
import com.eda.delivery.protocol.PlatformWireV2.Subject;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.mvp.MvpDataSourceService.DataSourceView;
import com.eda.mvp.MvpModelService.FieldDef;
import com.eda.mvp.MvpModelService.ModelView;
import com.eda.platform.PlatformPlanningV2.Entry;
import com.eda.platform.PlatformPlanningV2.FullReferenceObservation;
import com.eda.platform.PlatformPlanningV2.Projection;
import com.eda.product.BusinessMetadataV1;
import com.eda.product.BusinessMetadataV1.*;
import com.eda.product.LowCodeMappingV1;
import com.eda.product.LowCodeMappingV1.AbsentPolicy;
import com.eda.product.LowCodeMappingV1.Op;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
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
public class MvpMappingAssemblyService {
    public static final String ENGINE_ID = "mvp-v1";

    public record SourceFieldHint(String name, Type type, boolean required, boolean nullable) {
        public SourceFieldHint {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("sourceField name required");
            if (type == null || type == Type.MISSING) throw new IllegalArgumentException("sourceField type required");
        }
    }

    public record VisualRule(
            String targetField,
            String sourceField,
            Op operation,
            AbsentPolicy onMissing,
            AbsentPolicy onNull,
            String defaultValue,
            String constantValue,
            Map<String, String> dictionary
    ) {
        public VisualRule {
            if (targetField == null || targetField.isBlank()) {
                throw new IllegalArgumentException("targetField required");
            }
            if (operation == null) {
                throw new IllegalArgumentException("operation required");
            }
            onMissing = onMissing == null ? AbsentPolicy.ERROR : onMissing;
            onNull = onNull == null ? AbsentPolicy.ERROR : onNull;
            if (dictionary == null) {
                dictionary = Map.of();
            } else {
                Map<String, String> clean = new TreeMap<>();
                for (var entry : dictionary.entrySet()) {
                    if (entry.getKey() == null || entry.getValue() == null) {
                        throw new IllegalArgumentException("dictionary key and value must not be null");
                    }
                    clean.put(entry.getKey(), entry.getValue());
                }
                dictionary = Collections.unmodifiableMap(clean);
            }
        }
    }

    public record MappingRequest(
            String datasourceId,
            String modelId,
            List<SourceFieldHint> sourceFields,
            List<VisualRule> rules
    ) {
        public MappingRequest {
            if (datasourceId == null || datasourceId.isBlank()) throw new IllegalArgumentException("datasourceId required");
            if (modelId == null || modelId.isBlank()) throw new IllegalArgumentException("modelId required");
            if (rules == null || rules.isEmpty()) throw new IllegalArgumentException("rules required");
            for (VisualRule r : rules) {
                if (r == null) throw new IllegalArgumentException("mapping rule must not be null");
            }
            if (sourceFields != null) {
                for (SourceFieldHint sf : sourceFields) {
                    if (sf == null) throw new IllegalArgumentException("sourceField must not be null");
                }
            }
        }
    }

    public record AssembleRequest(
            String datasourceId,
            String modelId,
            List<SourceFieldHint> sourceFields,
            List<VisualRule> rules,
            String pipelineTitle,
            String pipelineDescription,
            boolean autoPublishPipeline
    ) {
        public AssembleRequest {
            if (datasourceId == null || datasourceId.isBlank()) throw new IllegalArgumentException("datasourceId required");
            if (modelId == null || modelId.isBlank()) throw new IllegalArgumentException("modelId required");
            if (rules == null || rules.isEmpty()) throw new IllegalArgumentException("rules required");
            for (VisualRule r : rules) {
                if (r == null) throw new IllegalArgumentException("mapping rule must not be null");
            }
            if (sourceFields != null) {
                for (SourceFieldHint sf : sourceFields) {
                    if (sf == null) throw new IllegalArgumentException("sourceField must not be null");
                }
            }
        }
    }

    public record PreviewSampleRow(String recordId, Map<String, Object> fields) {}

    public record MappingPreviewReport(
            String datasourceId,
            String modelId,
            int sourceRows,
            int mappedRows,
            String sourceProjectionDigest,
            String mappingDigest,
            String targetProjectionDigest,
            List<PreviewSampleRow> sampleRows
    ) {}

    public record StoredMapping(List<SourceFieldHint> sourceFields, List<VisualRule> rules) {}

    public record BindingView(
            String id,
            String datasourceId,
            String scopeKey,
            AccessMode accessMode,
            String targetId,
            String modelId,
            String sourceVersion,
            String modelDigest,
            String mappingDigest,
            String bindingDigest,
            int revision,
            List<SourceFieldHint> sourceFields,
            List<VisualRule> rules,
            String updatedBy,
            OffsetDateTime updatedAt
    ) {}

    public record AssembleResult(BindingView binding, PipelineCenter.Pipeline pipeline) {}

    public record TransformedObservation(
            FullReferenceObservation rawObservation,
            Projection targetProjection,
            String mappingDigest,
            List<SourceFieldHint> resolvedSourceFields
    ) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final MvpDataSourceService dataSources;
    private final MvpModelService models;
    private final ObjectProvider<PipelineCenter> pipelineCenterProvider;

    public MvpMappingAssemblyService(
            JdbcTemplate jdbc,
            PlatformTransactionManager txManager,
            ObjectMapper mapper,
            MvpDataSourceService dataSources,
            MvpModelService models,
            ObjectProvider<PipelineCenter> pipelineCenterProvider
    ) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.mapper = mapper;
        this.dataSources = dataSources;
        this.models = models;
        this.pipelineCenterProvider = pipelineCenterProvider;
    }

    public static String bindingId(String datasourceId, String modelId) {
        return datasourceId + "__" + modelId;
    }

    public static CanonicalTypedValue parseTypedLiteral(Type targetType, String raw) {
        if (raw == null) throw new IllegalArgumentException("literal value required");
        return switch (targetType) {
            case STRING -> new CanonicalTypedValue(Type.STRING, raw);
            case BOOLEAN -> {
                String t = raw.strip();
                if (!"true".equals(t) && !"false".equals(t)) {
                    throw new IllegalArgumentException("boolean literal must be 'true' or 'false'");
                }
                yield new CanonicalTypedValue(Type.BOOLEAN, Boolean.valueOf(t));
            }
            case INTEGER -> {
                String t = raw.strip();
                if (!t.matches("-?(0|[1-9][0-9]*)")) throw new IllegalArgumentException("invalid integer literal");
                yield new CanonicalTypedValue(Type.INTEGER, t);
            }
            case DECIMAL -> {
                String t = raw.strip();
                BigDecimal bd = new BigDecimal(t);
                yield new CanonicalTypedValue(Type.DECIMAL, PostgresJdbcSource.canonicalDecimal(bd));
            }
            case NULL -> new CanonicalTypedValue(Type.NULL, null);
            default -> throw new IllegalArgumentException("unsupported literal scalar type: " + targetType);
        };
    }

    private LowCodeMappingV1 compileEngine(
            Shape sourceShape,
            List<SourceFieldHint> declaredSourceFields,
            ModelView targetModelView,
            List<VisualRule> visualRules
    ) {
        if (visualRules == null || visualRules.isEmpty()) {
            throw new IllegalArgumentException("mapping rules required");
        }
        if (declaredSourceFields == null || declaredSourceFields.isEmpty()) {
            throw new IllegalArgumentException("sourceFields metadata required (discover datasource first)");
        }
        List<FieldSpec> srcSpecs = declaredSourceFields.stream()
                .map(f -> new FieldSpec(f.name(), f.type(), f.required(), f.nullable()))
                .toList();
        Model sourcePayloadModel = new Model("src-" + targetModelView.id(),
                List.of(new EntitySpec(sourceShape, srcSpecs)));

        List<FieldSpec> tgtSpecs = targetModelView.fields().stream().map(FieldDef::toSpec).toList();
        Model targetPayloadModel = new Model("tgt-" + targetModelView.id(),
                List.of(new EntitySpec(sourceShape, tgtSpecs)));

        Map<String, FieldDef> targetByName = new HashMap<>();
        for (FieldDef f : targetModelView.fields()) targetByName.put(f.name(), f);

        List<LowCodeMappingV1.Rule> compiledRules = new ArrayList<>(visualRules.size());
        for (VisualRule vr : visualRules) {
            FieldDef tf = targetByName.get(vr.targetField());
            if (tf == null) throw new IllegalArgumentException("unknown target field: " + vr.targetField());
            if (vr.operation() == Op.CONSTANT) {
                CanonicalTypedValue c = parseTypedLiteral(tf.type(), vr.constantValue());
                compiledRules.add(LowCodeMappingV1.Rule.constant(vr.targetField(), c));
            } else {
                boolean usesDefault = vr.onMissing() == AbsentPolicy.DEFAULT || vr.onNull() == AbsentPolicy.DEFAULT;
                CanonicalTypedValue fallback = usesDefault ? parseTypedLiteral(tf.type(), vr.defaultValue()) : null;
                Map<String, CanonicalTypedValue> dict = new TreeMap<>();
                if (vr.operation() == Op.DICTIONARY) {
                    for (var entry : vr.dictionary().entrySet()) {
                        dict.put(entry.getKey(), parseTypedLiteral(tf.type(), entry.getValue()));
                    }
                }
                compiledRules.add(new LowCodeMappingV1.Rule(
                        vr.targetField(),
                        vr.sourceField(),
                        vr.operation(),
                        vr.onMissing(),
                        vr.onNull(),
                        fallback,
                        null,
                        dict
                ));
            }
        }
        return new LowCodeMappingV1(
                sourcePayloadModel,
                targetPayloadModel,
                List.of(new LowCodeMappingV1.EntityMapping(sourceShape, compiledRules))
        );
    }

    private static List<SourceFieldHint> inferSourceHintsIfMissing(
            List<SourceFieldHint> provided,
            FullReferenceObservation obs
    ) {
        if (provided != null && !provided.isEmpty()) return List.copyOf(provided);
        Discovery disc = BusinessMetadataV1.discover(obs);
        if (disc.shapes().isEmpty()) {
            throw new IllegalArgumentException("empty source observation requires explicit sourceFields");
        }
        ShapeObservation shapeObs = disc.shapes().get(0);
        List<SourceFieldHint> out = new ArrayList<>();
        for (FieldObservation f : shapeObs.fields()) {
            List<Type> nonNull = f.observedTypes().stream().filter(t -> t != Type.NULL).toList();
            if (nonNull.size() > 1) {
                throw new IllegalArgumentException("mixed scalar types on source field " + f.name());
            }
            Type type = nonNull.isEmpty() ? Type.NULL : nonNull.get(0);
            boolean required = f.missing() == 0;
            boolean nullable = f.explicitNull() > 0 || type == Type.NULL;
            out.add(new SourceFieldHint(f.name(), type, required, nullable));
        }
        return List.copyOf(out);
    }

    private Shape resolveSourceShape(DataSourceView ds) {
        String container = ds.kind() == MvpDataSourceService.Kind.POSTGRES_JDBC
                ? ds.postgres().containerKey()
                : ds.rest().containerKey();
        return new Shape(Subject.RESOURCE, container, ds.resourceType(), null, null, null, null);
    }

    public TransformedObservation transformLive(
            DataSourceView ds,
            ModelView model,
            List<SourceFieldHint> rawHints,
            List<VisualRule> rules,
            long nextOrdinal
    ) {
        FullReferenceObservation rawObs = dataSources.readPublishedObservation(ds.id(), nextOrdinal);
        Shape sourceShape = resolveSourceShape(ds);
        List<SourceFieldHint> hints = inferSourceHintsIfMissing(rawHints, rawObs);
        LowCodeMappingV1 engine = compileEngine(sourceShape, hints, model, rules);
        Model canonicalModel = model.compile();

        Set<String> declaredNames = new HashSet<>();
        for (SourceFieldHint h : hints) declaredNames.add(h.name());

        List<Entry> targetEntries = new ArrayList<>(rawObs.sourceProjection().entries().size());
        for (Entry srcEntry : rawObs.sourceProjection().entries().values()) {
            // Retain only fields declared in source hints so extra unmapped columns in DB/REST don't reject the row
            Map<String, CanonicalTypedValue> filtered = new TreeMap<>();
            for (var kv : srcEntry.payload().fields().entrySet()) {
                if (declaredNames.contains(kv.getKey())) {
                    filtered.put(kv.getKey(), kv.getValue());
                }
            }
            ProjectionPayload projectedInput = ProjectionPayload.encode(filtered);
            ProjectionPayload mappedPayload = engine.map(srcEntry.key(), projectedInput);
            Key targetKey = Key.resource(model.containerKey(), model.resourceType(), srcEntry.key().id());
            canonicalModel.validate(targetKey, mappedPayload);
            targetEntries.add(new Entry(targetKey, mappedPayload));
        }
        Projection targetProj = new Projection(targetEntries);
        return new TransformedObservation(rawObs, targetProj, engine.digest(), hints);
    }

    private record AuthorizedPublishedPair(DataSourceView ds, ModelView model) {}

    private AuthorizedPublishedPair authorizePublishedRoute(Token actor, String datasourceId, String modelId) {
        // Authorize datasource & route FIRST so unauthorized callers receive uniform 404 (no existence oracle)
        DataSourceView headDs = dataSources.get(actor, datasourceId);
        MvpAuth.requireRoute(actor, headDs.id(), headDs.scopeKey(), modelId);
        ModelView headModel = models.get(actor, modelId);
        if (headDs.activeRevision() == null || headModel.activeRevision() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "datasource and target model must be published");
        }
        DataSourceView ds = dataSources.findPublished(datasourceId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "datasource is not published"));
        ModelView model = models.findPublished(modelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "business model is not published"));
        return new AuthorizedPublishedPair(ds, model);
    }

    public MappingPreviewReport preview(Token actor, MappingRequest req) {
        MvpAuth.requireAdmin(actor);
        var pair = authorizePublishedRoute(actor, req.datasourceId(), req.modelId());

        TransformedObservation result = transformLive(pair.ds(), pair.model(), req.sourceFields(), req.rules(), 1L);
        List<PreviewSampleRow> samples = new ArrayList<>();
        for (Entry e : result.targetProjection().entries().values()) {
            if (samples.size() >= 5) break;
            Map<String, Object> rowMap = new LinkedHashMap<>();
            for (var kv : e.payload().fields().entrySet()) {
                CanonicalTypedValue v = kv.getValue();
                rowMap.put(kv.getKey(), v.type() == Type.NULL ? null : v.value());
            }
            samples.add(new PreviewSampleRow(e.key().id(), rowMap));
        }
        return new MappingPreviewReport(
                pair.ds().id(),
                pair.model().id(),
                result.rawObservation().sourceProjection().entries().size(),
                result.targetProjection().entries().size(),
                result.rawObservation().sourceProjection().digest(),
                result.mappingDigest(),
                result.targetProjection().digest(),
                samples
        );
    }

    public static String computeBindingDigest(String bindingId, String sourceVersion, String modelDigest, String mappingDigest) {
        var d = new ReceiverProtocol.Digester("eda-mvp-route-binding-v1");
        d.add(bindingId);
        d.add(sourceVersion);
        d.add(modelDigest);
        d.add(mappingDigest);
        return d.finish();
    }

    public AssembleResult assemble(Token actor, AssembleRequest req) {
        MvpAuth.requireAdmin(actor);
        var pair = authorizePublishedRoute(actor, req.datasourceId(), req.modelId());
        DataSourceView ds = pair.ds();
        ModelView model = pair.model();

        // Single live dry-run outside DB transaction to validate mapping rules & infer source hints
        TransformedObservation dryRun = transformLive(ds, model, req.sourceFields(), req.rules(), 1L);
        List<SourceFieldHint> hints = dryRun.resolvedSourceFields();

        String bid = bindingId(ds.id(), model.id());
        String mappingJson = encodeStoredMapping(new StoredMapping(hints, req.rules()));
        String bindingDigest = computeBindingDigest(bid, ds.registrationVersion(), model.modelDigest(), dryRun.mappingDigest());
        AccessMode mode = ds.accessMode();
        Route controlRoute = new Route(ENGINE_ID, ds.id(), ds.scopeKey(), mode, model.id());
        String pTitle = (req.pipelineTitle() == null || req.pipelineTitle().isBlank())
                ? (ds.title() + " → " + model.title())
                : req.pipelineTitle().strip();
        String pDesc = req.pipelineDescription() == null ? "" : req.pipelineDescription().strip();

        PipelineCenter center = pipelineCenterProvider.getObject();
        try {
            return Objects.requireNonNull(tx.execute(status -> {
                PipelineCenter.Pipeline matched = center.findByRoute(actor, controlRoute).orElse(null);
                if (matched != null && matched.active() != null && !req.autoPublishPipeline()
                        && !matched.latest().binding().equals(bindingDigest)) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "cannot overwrite active route binding without autoPublishPipeline=true");
                }

                var existing = jdbc.query("SELECT revision FROM eda_mvp_route_binding WHERE id = ? FOR UPDATE",
                        (rs, i) -> rs.getInt(1), bid).stream().findFirst();
                if (existing.isEmpty()) {
                    jdbc.update("""
                            INSERT INTO eda_mvp_route_binding(id, datasource_id, scope_key, access_mode, target_id,
                                    model_id, source_version, model_digest, mapping_json, mapping_digest,
                                    binding_digest, revision, updated_by)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                            """, bid, ds.id(), ds.scopeKey(), mode.name(), model.id(), model.id(),
                            ds.registrationVersion(), model.modelDigest(), mappingJson, dryRun.mappingDigest(),
                            bindingDigest, actor.principalId());
                    jdbc.update("INSERT INTO eda_mvp_checkpoint(binding_id) VALUES (?)", bid);
                } else {
                    jdbc.update("""
                            UPDATE eda_mvp_route_binding
                            SET source_version = ?, model_digest = ?, mapping_json = ?, mapping_digest = ?,
                                binding_digest = ?, revision = revision + 1, updated_by = ?, updated_at = CURRENT_TIMESTAMP
                            WHERE id = ?
                            """, ds.registrationVersion(), model.modelDigest(), mappingJson, dryRun.mappingDigest(),
                            bindingDigest, actor.principalId(), bid);
                }
                BindingView savedBinding = jdbc.queryForObject(
                        "SELECT * FROM eda_mvp_route_binding WHERE id = ?", this::readBinding, bid);

                PipelineCenter.Pipeline pipeline;
                if (matched == null) {
                    pipeline = center.save(actor, null, new PipelineCenter.Draft(controlRoute, pTitle, pDesc, 0));
                } else {
                    pipeline = center.save(actor, matched.id(),
                            new PipelineCenter.Draft(controlRoute, pTitle, pDesc, matched.latest().version()));
                }
                if (req.autoPublishPipeline()) {
                    pipeline = center.transition(actor, pipeline.id(), pipeline.latest().version(), true);
                }
                return new AssembleResult(Objects.requireNonNull(savedBinding), pipeline);
            }));
        } catch (DuplicateKeyException dup) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
    }

    public List<BindingView> listBindings(Token actor) {
        MvpAuth.requireReader(actor);
        return jdbc.query("SELECT * FROM eda_mvp_route_binding ORDER BY updated_at DESC, id LIMIT 200", this::readBinding)
                .stream()
                .filter(b -> actor.allows(b.datasourceId(), b.scopeKey(), b.targetId()))
                .toList();
    }

    public BindingView findBindingByRoute(String datasourceId, String scopeKey, AccessMode mode, String targetId) {
        return jdbc.query("""
                SELECT * FROM eda_mvp_route_binding
                WHERE datasource_id = ? AND scope_key = ? AND access_mode = ? AND target_id = ?
                """, this::readBinding, datasourceId, scopeKey, mode.name(), targetId)
                .stream().findFirst().orElse(null);
    }

    public BindingView requireBinding(String bindingId) {
        return jdbc.query("SELECT * FROM eda_mvp_route_binding WHERE id = ?", this::readBinding, bindingId)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "binding not found"));
    }

    private String encodeStoredMapping(StoredMapping sm) {
        try {
            return mapper.writeValueAsString(sm);
        } catch (IOException e) {
            throw new IllegalArgumentException("failed to serialize mapping");
        }
    }

    private StoredMapping decodeStoredMapping(String json) {
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (IOException e) {
            throw new IllegalStateException("corrupted stored mapping", e);
        }
    }

    private BindingView readBinding(ResultSet rs, int idx) throws SQLException {
        StoredMapping sm = decodeStoredMapping(rs.getString("mapping_json"));
        return new BindingView(
                rs.getString("id"),
                rs.getString("datasource_id"),
                rs.getString("scope_key"),
                AccessMode.valueOf(rs.getString("access_mode")),
                rs.getString("target_id"),
                rs.getString("model_id"),
                rs.getString("source_version"),
                rs.getString("model_digest"),
                rs.getString("mapping_digest"),
                rs.getString("binding_digest"),
                rs.getInt("revision"),
                sm.sourceFields(),
                sm.rules(),
                rs.getString("updated_by"),
                rs.getObject("updated_at", OffsetDateTime.class)
        );
    }
}
