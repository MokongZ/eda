package com.eda.mvp;

import com.eda.config.ApiSecurityProperties.Role;
import com.eda.config.ApiSecurityProperties.Token;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.ExtractionScope;
import com.eda.platform.PlatformPlanningV2.FullReferenceObservation;
import com.eda.product.BusinessMetadataV1;
import com.eda.product.BusinessMetadataV1.Discovery;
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
public class MvpDataSourceService {
    private static final String ID_PATTERN = "[A-Za-z0-9_-]{1,128}";
    private static final String TYPE_PATTERN = "[A-Za-z_][A-Za-z0-9_-]{0,127}";
    private static final int MAX_DATASOURCES = 200;

    public enum Kind { POSTGRES_JDBC, REST_JSON }

    public record StoredConfig(PostgresJdbcSource.Config postgres, RestJsonSource.Config rest) {}

    public record DataSourceDraft(
            String id,
            String scopeKey,
            Kind kind,
            String title,
            String description,
            String resourceType,
            PostgresJdbcSource.Config postgres,
            RestJsonSource.Config rest,
            int expected
    ) {
        public DataSourceDraft {
            if (id == null || !id.matches(ID_PATTERN)) throw new IllegalArgumentException("invalid datasource id");
            if (!ExtractionScope.isCanonical(scopeKey) || scopeKey.length() > 256 || "*".equals(scopeKey)) {
                throw new IllegalArgumentException("invalid scopeKey");
            }
            if (kind == null) throw new IllegalArgumentException("kind required");
            title = title == null ? "" : title.strip();
            description = description == null ? "" : description.strip();
            if (title.isEmpty() || title.length() > 120 || description.length() > 1000 || expected < 0) {
                throw new IllegalArgumentException("invalid title/description/expected");
            }
            if (resourceType == null || !resourceType.matches(TYPE_PATTERN)) {
                throw new IllegalArgumentException("invalid resourceType");
            }
            if (kind == Kind.POSTGRES_JDBC) {
                if (postgres == null || rest != null) throw new IllegalArgumentException("postgres config required");
            } else {
                if (rest == null || postgres != null) throw new IllegalArgumentException("rest config required");
            }
        }
    }

    public record DataSourceView(
            String id,
            String scopeKey,
            Kind kind,
            String title,
            String description,
            String resourceType,
            PostgresJdbcSource.Config postgres,
            RestJsonSource.Config rest,
            int revision,
            Integer activeRevision,
            String registrationVersion,
            String action,
            String updatedBy,
            OffsetDateTime updatedAt
    ) {
        public AccessMode accessMode() {
            return kind == Kind.POSTGRES_JDBC ? AccessMode.BATCH : AccessMode.API;
        }
    }

    public record ConnectionTestReport(
            boolean ok,
            Kind kind,
            String endpointOrContainer,
            int observedRows,
            List<String> fields
    ) {}

    private record LockedHead(String scopeKey, Kind kind, int revision, Integer activeRevision) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final EndpointGuard guard;

    public MvpDataSourceService(JdbcTemplate jdbc, PlatformTransactionManager txManager,
                                ObjectMapper mapper, EndpointGuard guard) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.mapper = mapper;
        this.guard = guard;
    }

    public List<String> allowedEndpoints() { return guard.allowedEndpoints(); }
    public List<String> credentialRefs() { return guard.configuredCredentialRefs(); }

    private static ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT); }
    private static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }

    private String encodeConfig(Kind kind, PostgresJdbcSource.Config pg, RestJsonSource.Config rest) {
        try {
            return mapper.writeValueAsString(new StoredConfig(kind == Kind.POSTGRES_JDBC ? pg : null,
                    kind == Kind.REST_JSON ? rest : null));
        } catch (IOException e) {
            throw new IllegalArgumentException("failed to serialize datasource config");
        }
    }

    private StoredConfig decodeConfig(String json) {
        try {
            return mapper.readValue(json, StoredConfig.class);
        } catch (IOException e) {
            throw new IllegalStateException("corrupted stored datasource config", e);
        }
    }

    private static String registrationDigest(String id, String scope, Kind kind, String resourceType,
                                             PostgresJdbcSource.Config pg, RestJsonSource.Config rest) {
        var d = new ReceiverProtocol.Digester("eda-mvp-datasource-reg-v1");
        d.add(id);
        d.add(scope);
        d.add(kind.name());
        d.add(resourceType);
        d.add(kind == Kind.POSTGRES_JDBC ? pg.digest() : rest.digest());
        return d.finish();
    }

    private DataSourceView readRow(ResultSet rs, int idx) throws SQLException {
        Kind kind = Kind.valueOf(rs.getString("kind"));
        StoredConfig cfg = decodeConfig(rs.getString("config_json"));
        return new DataSourceView(
                rs.getString("id"),
                rs.getString("scope_key"),
                kind,
                rs.getString("title"),
                rs.getString("description"),
                rs.getString("resource_type"),
                cfg.postgres(),
                cfg.rest(),
                rs.getInt("revision"),
                rs.getObject("active_revision", Integer.class),
                rs.getString("registration_version"),
                rs.getString("action"),
                rs.getString("updated_by"),
                rs.getObject("updated_at", OffsetDateTime.class)
        );
    }

    private static final String SELECT_HEAD = """
            SELECT d.id, d.scope_key, d.kind, d.title, d.description, d.resource_type, d.config_json,
                   d.revision, d.active_revision, d.registration_version, v.action, d.updated_by, d.updated_at
            FROM eda_datasource d
            JOIN eda_datasource_revision v ON d.id = v.datasource_id AND d.revision = v.revision
            """;

    private static final String SELECT_PUBLISHED = """
            SELECT d.id, v.scope_key, v.kind, v.title, v.description, v.resource_type, v.config_json,
                   v.revision, d.active_revision, d.registration_version, v.action, v.actor AS updated_by, v.created_at AS updated_at
            FROM eda_datasource d
            JOIN eda_datasource_revision v ON d.id = v.datasource_id AND d.active_revision = v.revision
            """;

    public List<DataSourceView> list(Token actor) {
        MvpAuth.requireReader(actor);
        return jdbc.query(SELECT_HEAD + " ORDER BY d.updated_at DESC, d.id LIMIT ?", this::readRow, MAX_DATASOURCES)
                .stream()
                .filter(ds -> MvpAuth.allowsSourceScope(actor, ds.id(), ds.scopeKey()))
                .toList();
    }

    public DataSourceView get(Token actor, String id) {
        MvpAuth.requireReader(actor);
        DataSourceView ds = jdbc.query(SELECT_HEAD + " WHERE d.id = ?", this::readRow, id)
                .stream().findFirst().orElseThrow(MvpDataSourceService::notFound);
        MvpAuth.requireSourceScope(actor, ds.id(), ds.scopeKey());
        return ds;
    }

    public DataSourceView save(Token actor, boolean create, DataSourceDraft draft) {
        MvpAuth.requireAdmin(actor);
        MvpAuth.requireSourceScope(actor, draft.id(), draft.scopeKey());
        if (create && draft.expected() != 0) throw conflict();
        if (!create && draft.expected() < 1) throw conflict();

        String cfgJson = encodeConfig(draft.kind(), draft.postgres(), draft.rest());
        String digest = registrationDigest(draft.id(), draft.scopeKey(), draft.kind(),
                draft.resourceType(), draft.postgres(), draft.rest());

        try {
            return tx.execute(status -> {
                if (create) {
                    Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM eda_datasource", Integer.class);
                    if (total != null && total >= MAX_DATASOURCES) throw conflict();
                    var exists = jdbc.queryForList("SELECT id FROM eda_datasource WHERE id = ?", String.class, draft.id());
                    if (!exists.isEmpty()) throw conflict();
                    jdbc.update("""
                            INSERT INTO eda_datasource(id, scope_key, kind, title, description, resource_type,
                                                       config_json, revision, updated_by)
                            VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?)
                            """, draft.id(), draft.scopeKey(), draft.kind().name(), draft.title(),
                            draft.description(), draft.resourceType(), cfgJson, actor.principalId());
                } else {
                    var current = jdbc.query(
                            "SELECT scope_key, kind, revision, active_revision FROM eda_datasource WHERE id = ? FOR UPDATE",
                            (rs, i) -> new LockedHead(
                                    rs.getString(1),
                                    Kind.valueOf(rs.getString(2)),
                                    rs.getInt(3),
                                    rs.getObject(4, Integer.class)
                            ),
                            draft.id()
                    ).stream().findFirst().orElseThrow(MvpDataSourceService::notFound);
                    MvpAuth.requireSourceScope(actor, draft.id(), current.scopeKey());
                    if (!current.scopeKey().equals(draft.scopeKey()) || current.kind() != draft.kind()
                            || current.revision() != draft.expected()) {
                        throw conflict();
                    }
                    int updated = jdbc.update("""
                            UPDATE eda_datasource
                            SET title = ?, description = ?, resource_type = ?, config_json = ?,
                                revision = revision + 1, updated_by = ?, updated_at = CURRENT_TIMESTAMP
                            WHERE id = ? AND revision = ?
                            """, draft.title(), draft.description(), draft.resourceType(), cfgJson,
                            actor.principalId(), draft.id(), draft.expected());
                    if (updated != 1) throw conflict();
                }
                int nextRev = draft.expected() + 1;
                jdbc.update("""
                        INSERT INTO eda_datasource_revision(datasource_id, revision, scope_key, kind, title, description,
                                                            resource_type, config_json, config_digest, action, actor)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', ?)
                        """, draft.id(), nextRev, draft.scopeKey(), draft.kind().name(), draft.title(),
                        draft.description(), draft.resourceType(), cfgJson, digest, actor.principalId());
                return jdbc.queryForObject(SELECT_HEAD + " WHERE d.id = ?", this::readRow, draft.id());
            });
        } catch (DuplicateKeyException dup) {
            throw conflict();
        }
    }

    public DataSourceView transition(Token actor, String id, int expected, boolean publish) {
        MvpAuth.requireAdmin(actor);
        DataSourceView current = get(actor, id);
        if (current.revision() != expected) throw conflict();
        if (publish && !"DRAFT".equals(current.action())) throw conflict();
        if (!publish && current.activeRevision() == null) throw conflict();

        String cfgJson = encodeConfig(current.kind(), current.postgres(), current.rest());
        String regVer = registrationDigest(current.id(), current.scopeKey(), current.kind(),
                current.resourceType(), current.postgres(), current.rest());
        int next = Math.addExact(expected, 1);

        try {
            return tx.execute(status -> {
                var locked = jdbc.query(
                        "SELECT scope_key, kind, revision, active_revision FROM eda_datasource WHERE id = ? FOR UPDATE",
                        (rs, i) -> new LockedHead(
                                rs.getString(1),
                                Kind.valueOf(rs.getString(2)),
                                rs.getInt(3),
                                rs.getObject(4, Integer.class)
                        ),
                        id
                ).stream().findFirst().orElseThrow(MvpDataSourceService::notFound);
                if (locked.revision() != expected || (!publish && locked.activeRevision() == null)) {
                    throw conflict();
                }
                int updated = jdbc.update("""
                        UPDATE eda_datasource
                        SET revision = ?, active_revision = ?, registration_version = ?,
                            updated_by = ?, updated_at = CURRENT_TIMESTAMP
                        WHERE id = ? AND revision = ?
                        """, next, publish ? next : null, publish ? regVer : null,
                        actor.principalId(), id, expected);
                if (updated != 1) throw conflict();
                jdbc.update("""
                        INSERT INTO eda_datasource_revision(datasource_id, revision, scope_key, kind, title, description,
                                                            resource_type, config_json, config_digest, action, actor)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, id, next, current.scopeKey(), current.kind().name(), current.title(),
                        current.description(), current.resourceType(), cfgJson, regVer,
                        publish ? "PUBLISHED" : "DISABLED", actor.principalId());
                return jdbc.queryForObject(SELECT_HEAD + " WHERE d.id = ?", this::readRow, id);
            });
        } catch (DuplicateKeyException dup) {
            throw conflict();
        }
    }

    public ConnectionTestReport testAdhoc(Token actor, DataSourceDraft draft) {
        MvpAuth.requireAdmin(actor);
        MvpAuth.requireSourceScope(actor, draft.id(), draft.scopeKey());
        return runConnectionCheck(draft.kind(), draft.postgres(), draft.rest());
    }

    public ConnectionTestReport testSaved(Token actor, String id) {
        MvpAuth.requireAdmin(actor);
        DataSourceView ds = get(actor, id);
        return runConnectionCheck(ds.kind(), ds.postgres(), ds.rest());
    }

    private ConnectionTestReport runConnectionCheck(Kind kind, PostgresJdbcSource.Config pg, RestJsonSource.Config rest) {
        if (kind == Kind.POSTGRES_JDBC) {
            var res = PostgresJdbcSource.testConnection(pg, guard);
            return new ConnectionTestReport(res.ok(), kind, res.container(), res.sampledCount(),
                    res.columns().stream().map(c -> c.name() + " (" + c.dataType() + ")").toList());
        }
        var res = RestJsonSource.testConnection(rest, guard);
        return new ConnectionTestReport(res.ok(), kind, res.endpoint(), res.recordCount(), res.sampleFields());
    }

    public Discovery discover(Token actor, String id) {
        MvpAuth.requireObserver(actor);
        DataSourceView head = get(actor, id);
        // Never execute an unpublished draft config on behalf of non-admins, and always read the
        // published revision snapshot whenever one is active so discovery matches preview/assembly.
        final DataSourceView target;
        if (head.activeRevision() != null) {
            target = requirePublished(id);
        } else if (actor.roles().contains(Role.SOURCE_ADMIN) && "DRAFT".equals(head.action())) {
            target = head;
        } else {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "datasource must be published before discovery");
        }
        FullReferenceObservation obs = readFromView(target, 1L);
        return BusinessMetadataV1.discover(obs);
    }

    public Optional<DataSourceView> findPublished(String id) {
        return jdbc.query(SELECT_PUBLISHED + " WHERE d.id = ? AND d.registration_version IS NOT NULL", this::readRow, id)
                .stream().findFirst();
    }

    public Set<String> listPublishedIds() {
        return Set.copyOf(jdbc.queryForList(
                "SELECT id FROM eda_datasource WHERE active_revision IS NOT NULL AND registration_version IS NOT NULL",
                String.class));
    }

    public DataSourceView requirePublished(String id) {
        return findPublished(id)
                .orElseThrow(() -> new IllegalArgumentException("datasource is not published: " + id));
    }

    public FullReferenceObservation readPublishedObservation(String id, long ordinal) {
        DataSourceView published = requirePublished(id);
        return readFromView(published, ordinal);
    }

    private FullReferenceObservation readFromView(DataSourceView ds, long ordinal) {
        String regVer = (ds.activeRevision() != null && ds.registrationVersion() != null)
                ? ds.registrationVersion()
                : registrationDigest(ds.id(), ds.scopeKey(), ds.kind(), ds.resourceType(), ds.postgres(), ds.rest());
        if (ds.kind() == Kind.POSTGRES_JDBC) {
            return PostgresJdbcSource.readObservation(
                    ds.id(), ds.scopeKey(), ds.resourceType(), regVer, ordinal, ds.postgres(), guard);
        }
        return RestJsonSource.readObservation(
                ds.id(), ds.scopeKey(), ds.resourceType(), regVer, ordinal, ds.rest(), guard);
    }
}
