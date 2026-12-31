package com.eda.mvp;

import com.eda.config.ApiSecurityProperties.Token;
import com.eda.delivery.protocol.PlatformWireV2.Subject;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.product.BusinessMetadataV1.EntitySpec;
import com.eda.product.BusinessMetadataV1.FieldSpec;
import com.eda.product.BusinessMetadataV1.Model;
import com.eda.product.BusinessMetadataV1.Shape;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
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
public class MvpModelService {
    private static final String ID_PATTERN = "[A-Za-z0-9_-]{1,120}";
    private static final String TYPE_PATTERN = "[A-Za-z_][A-Za-z0-9_-]{0,127}";
    private static final int MAX_MODELS = 200;

    public record FieldDef(String name, Type type, boolean required, boolean nullable) {
        public FieldDef {
            if (type == Type.NULL || type == Type.MISSING || type == null) {
                throw new IllegalArgumentException("business model field requires a concrete scalar type");
            }
            new FieldSpec(name, type, required, nullable);
        }
        public FieldSpec toSpec() { return new FieldSpec(name, type, required, nullable); }
    }

    public record ModelDraft(
            String id,
            String title,
            String description,
            String resourceType,
            List<FieldDef> fields,
            int expected
    ) {
        public ModelDraft {
            if (id == null || !id.matches(ID_PATTERN)) throw new IllegalArgumentException("invalid model id");
            title = title == null ? "" : title.strip();
            description = description == null ? "" : description.strip();
            if (title.isEmpty() || title.length() > 120 || description.length() > 1000 || expected < 0) {
                throw new IllegalArgumentException("invalid model title/description/expected");
            }
            if (resourceType == null || !resourceType.matches(TYPE_PATTERN)) {
                throw new IllegalArgumentException("invalid model resourceType");
            }
            if (fields == null || fields.isEmpty() || fields.size() > 256) {
                throw new IllegalArgumentException("business model requires 1 to 256 fields");
            }
            for (FieldDef f : fields) {
                if (f == null) throw new IllegalArgumentException("model field entry must not be null");
            }
            fields = List.copyOf(fields);
            compileStatic(id, "model." + id, resourceType, fields);
        }
    }

    public record ModelView(
            String id,
            String title,
            String description,
            String containerKey,
            String resourceType,
            List<FieldDef> fields,
            int revision,
            Integer activeRevision,
            String modelDigest,
            String action,
            String updatedBy,
            OffsetDateTime updatedAt
    ) {
        public Shape canonicalShape() {
            return new Shape(Subject.RESOURCE, containerKey, resourceType, null, null, null, null);
        }
        public Model compile() {
            return compileStatic(id, containerKey, resourceType, fields);
        }
    }

    private record LockedModelHead(String resourceType, int revision, Integer activeRevision) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;

    public MvpModelService(JdbcTemplate jdbc, PlatformTransactionManager txManager, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.mapper = mapper;
    }

    public static Model compileStatic(String id, String containerKey, String resourceType, List<FieldDef> fields) {
        Shape shape = new Shape(Subject.RESOURCE, containerKey, resourceType, null, null, null, null);
        List<FieldSpec> specs = fields.stream().map(FieldDef::toSpec).toList();
        return new Model(id, List.of(new EntitySpec(shape, specs)));
    }

    private static ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT); }
    private static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }

    private String encodeFields(List<FieldDef> fields) {
        try {
            return mapper.writeValueAsString(fields);
        } catch (IOException e) {
            throw new IllegalArgumentException("failed to serialize model fields");
        }
    }

    private List<FieldDef> decodeFields(String json) {
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (IOException e) {
            throw new IllegalStateException("corrupted stored model fields", e);
        }
    }

    private ModelView readRow(ResultSet rs, int idx) throws SQLException {
        return new ModelView(
                rs.getString("id"),
                rs.getString("title"),
                rs.getString("description"),
                rs.getString("container_key"),
                rs.getString("resource_type"),
                decodeFields(rs.getString("fields_json")),
                rs.getInt("revision"),
                rs.getObject("active_revision", Integer.class),
                rs.getString("model_digest"),
                rs.getString("action"),
                rs.getString("updated_by"),
                rs.getObject("updated_at", OffsetDateTime.class)
        );
    }

    private static final String SELECT_HEAD = """
            SELECT m.id, m.title, m.description, m.container_key, m.resource_type, m.fields_json,
                   m.revision, m.active_revision, m.model_digest, v.action, m.updated_by, m.updated_at
            FROM eda_data_model m
            JOIN eda_data_model_revision v ON m.id = v.model_id AND m.revision = v.revision
            """;

    private static final String SELECT_PUBLISHED = """
            SELECT m.id, v.title, v.description, v.container_key, v.resource_type, v.fields_json,
                   v.revision, m.active_revision, m.model_digest, v.action, v.actor AS updated_by, v.created_at AS updated_at
            FROM eda_data_model m
            JOIN eda_data_model_revision v ON m.id = v.model_id AND m.active_revision = v.revision
            """;

    public List<ModelView> list(Token actor) {
        MvpAuth.requireReader(actor);
        return jdbc.query(SELECT_HEAD + " ORDER BY m.updated_at DESC, m.id LIMIT ?", this::readRow, MAX_MODELS);
    }

    public ModelView get(Token actor, String id) {
        MvpAuth.requireReader(actor);
        return jdbc.query(SELECT_HEAD + " WHERE m.id = ?", this::readRow, id)
                .stream().findFirst().orElseThrow(MvpModelService::notFound);
    }

    public ModelView save(Token actor, boolean create, ModelDraft draft) {
        MvpAuth.requireAdmin(actor);
        if (create && draft.expected() != 0) throw conflict();
        if (!create && draft.expected() < 1) throw conflict();

        String containerKey = "model." + draft.id();
        Model compiled = compileStatic(draft.id(), containerKey, draft.resourceType(), draft.fields());
        String fieldsJson = encodeFields(draft.fields());

        try {
            return tx.execute(status -> {
                if (create) {
                    Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM eda_data_model", Integer.class);
                    if (total != null && total >= MAX_MODELS) throw conflict();
                    if (!jdbc.queryForList("SELECT id FROM eda_data_model WHERE id = ?", String.class, draft.id()).isEmpty()) {
                        throw conflict();
                    }
                    jdbc.update("""
                            INSERT INTO eda_data_model(id, title, description, container_key, resource_type,
                                                       fields_json, revision, updated_by)
                            VALUES (?, ?, ?, ?, ?, ?, 1, ?)
                            """, draft.id(), draft.title(), draft.description(), containerKey,
                            draft.resourceType(), fieldsJson, actor.principalId());
                } else {
                    var current = jdbc.query(
                            "SELECT resource_type, revision, active_revision FROM eda_data_model WHERE id = ? FOR UPDATE",
                            (rs, i) -> new LockedModelHead(rs.getString(1), rs.getInt(2), rs.getObject(3, Integer.class)),
                            draft.id()
                    ).stream().findFirst().orElseThrow(MvpModelService::notFound);
                    if (!current.resourceType().equals(draft.resourceType()) || current.revision() != draft.expected()) {
                        throw conflict();
                    }
                    int updated = jdbc.update("""
                            UPDATE eda_data_model
                            SET title = ?, description = ?, fields_json = ?, revision = revision + 1,
                                updated_by = ?, updated_at = CURRENT_TIMESTAMP
                            WHERE id = ? AND revision = ?
                            """, draft.title(), draft.description(), fieldsJson,
                            actor.principalId(), draft.id(), draft.expected());
                    if (updated != 1) throw conflict();
                }
                int nextRev = draft.expected() + 1;
                jdbc.update("""
                        INSERT INTO eda_data_model_revision(model_id, revision, title, description, container_key,
                                                            resource_type, fields_json, model_digest, action, actor)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', ?)
                        """, draft.id(), nextRev, draft.title(), draft.description(), containerKey,
                        draft.resourceType(), fieldsJson, compiled.digest(), actor.principalId());
                return jdbc.queryForObject(SELECT_HEAD + " WHERE m.id = ?", this::readRow, draft.id());
            });
        } catch (DuplicateKeyException dup) {
            throw conflict();
        }
    }

    public ModelView transition(Token actor, String id, int expected, boolean publish) {
        MvpAuth.requireAdmin(actor);
        ModelView current = get(actor, id);
        if (current.revision() != expected) throw conflict();
        if (publish && !"DRAFT".equals(current.action())) throw conflict();
        if (!publish && current.activeRevision() == null) throw conflict();

        Model compiled = current.compile();
        String fieldsJson = encodeFields(current.fields());
        int next = Math.addExact(expected, 1);

        try {
            return tx.execute(status -> {
                var locked = jdbc.query(
                        "SELECT resource_type, revision, active_revision FROM eda_data_model WHERE id = ? FOR UPDATE",
                        (rs, i) -> new LockedModelHead(rs.getString(1), rs.getInt(2), rs.getObject(3, Integer.class)),
                        id
                ).stream().findFirst().orElseThrow(MvpModelService::notFound);
                if (locked.revision() != expected || (!publish && locked.activeRevision() == null)) {
                    throw conflict();
                }
                int updated = jdbc.update("""
                        UPDATE eda_data_model
                        SET revision = ?, active_revision = ?, model_digest = ?,
                            updated_by = ?, updated_at = CURRENT_TIMESTAMP
                        WHERE id = ? AND revision = ?
                        """, next, publish ? next : null, publish ? compiled.digest() : null,
                        actor.principalId(), id, expected);
                if (updated != 1) throw conflict();
                jdbc.update("""
                        INSERT INTO eda_data_model_revision(model_id, revision, title, description, container_key,
                                                            resource_type, fields_json, model_digest, action, actor)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, id, next, current.title(), current.description(), current.containerKey(),
                        current.resourceType(), fieldsJson, compiled.digest(),
                        publish ? "PUBLISHED" : "DISABLED", actor.principalId());
                return jdbc.queryForObject(SELECT_HEAD + " WHERE m.id = ?", this::readRow, id);
            });
        } catch (DuplicateKeyException dup) {
            throw conflict();
        }
    }

    public List<ModelView> listPublished() {
        return jdbc.query(SELECT_PUBLISHED + " WHERE m.model_digest IS NOT NULL ORDER BY m.updated_at DESC, m.id LIMIT ?",
                this::readRow, MAX_MODELS);
    }

    public Optional<ModelView> findPublished(String id) {
        return jdbc.query(SELECT_PUBLISHED + " WHERE m.id = ? AND m.model_digest IS NOT NULL", this::readRow, id)
                .stream().findFirst();
    }

    public ModelView requirePublished(String id) {
        return findPublished(id)
                .orElseThrow(() -> new IllegalArgumentException("business model is not published: " + id));
    }
}
