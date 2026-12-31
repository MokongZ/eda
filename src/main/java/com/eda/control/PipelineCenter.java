package com.eda.control;

import com.eda.config.ApiSecurityProperties.Role;
import com.eda.config.ApiSecurityProperties.Token;
import com.eda.control.ExecutionPort.*;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.enums.AccessMode;
import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.eda.config.ApiSecurityProperties.Role.*;

@Service
public class PipelineCenter {
    static final int MAX_PIPELINES_PER_ROUTE = 50;
    static final int MAX_LIST_LIMIT = 200;

    public record Draft(Route route, String title, String description, int expected) {
        public Draft {
            if (route == null) throw new IllegalArgumentException("route required");
            title = title == null ? "" : title.strip();
            description = description == null ? "" : description.strip();
            if (title.isEmpty() || title.length() > 120 || description.length() > 1000 || expected < 0)
                throw new IllegalArgumentException("invalid draft");
        }
    }
    public record Revision(int version, String title, String description, String binding, String action,
                           String actor, OffsetDateTime createdAt) {}
    public record Pipeline(String id, Route route, Integer active, Revision latest) {}
    public record Launch(UUID requestId, int version) {}
    public record Run(String id, int version, String actor, OffsetDateTime createdAt, Result result) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Map<String, ExecutionPort> ports;
    private final boolean postgres;

    public PipelineCenter(JdbcTemplate jdbc, PlatformTransactionManager manager, List<ExecutionPort> extensions) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.ports = extensions.stream().collect(Collectors.toUnmodifiableMap(ExecutionPort::id, Function.identity()));
        this.postgres = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) c ->
                "PostgreSQL".equalsIgnoreCase(c.getMetaData().getDatabaseProductName())));
    }
    private static long routeLockKey(Route r) {
        var d = new ReceiverProtocol.Digester("eda-pipeline-route-lock-v1");
        d.add(r.engine()); d.add(r.source()); d.add(r.scope()); d.add(r.mode().name()); d.add(r.target());
        byte[] hex = HexFormat.of().parseHex(d.finish());
        return ByteBuffer.wrap(hex, 0, 8).getLong();
    }

    private static ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT); }
    private static ResponseStatusException hidden() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }
    private static void require(Token actor, Role role) {
        if (!actor.roles().contains(role)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    private static void requireReader(Token actor) {
        if (!actor.roles().contains(OBSERVER) && !actor.roles().contains(OPERATOR)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }
    static String engineKey(String pipelineId, String requestId) {
        var d = new ReceiverProtocol.Digester("eda-pipeline-run-key-v1");
        d.add(pipelineId);
        d.add(requestId);
        return "pl_" + d.finish().substring(0, 40);
    }

    public List<Choice> choices(Token actor) {
        requireReader(actor);
        return ports.values().stream().flatMap(p -> p.choices(actor).stream()).toList();
    }
    private ExecutionPort port(Token actor, Route r) {
        requireReader(actor);
        var p = ports.get(r.engine());
        if (p == null || !actor.allows(r.source(), r.scope(), r.target())) throw hidden();
        return p;
    }
    private static Revision revision(ResultSet rs) throws SQLException {
        return new Revision(rs.getInt("revision"), rs.getString("title"), rs.getString("description"),
                rs.getString("binding_version"), rs.getString("action"), rs.getString("actor"),
                rs.getObject("created_at", OffsetDateTime.class));
    }
    private static final String HEAD = """
        SELECT p.id,p.engine,p.source_id,p.scope_key,p.access_mode,p.target_id,p.active_revision,v.*
        FROM eda_pipeline p JOIN eda_pipeline_revision v ON p.id=v.pipeline_id AND p.revision=v.revision
        """;
    private static Pipeline read(ResultSet rs, int index) throws SQLException {
        Route route = new Route(rs.getString("engine"), rs.getString("source_id"), rs.getString("scope_key"),
                AccessMode.valueOf(rs.getString("access_mode")), rs.getString("target_id"));
        return new Pipeline(rs.getString("id"), route, rs.getObject("active_revision", Integer.class), revision(rs));
    }
    public List<Pipeline> list(Token actor) {
        var choices = choices(actor);
        if (choices.isEmpty()) return List.of();
        return jdbc.query(HEAD + " ORDER BY v.created_at DESC,p.id LIMIT ?", PipelineCenter::read, MAX_LIST_LIMIT).stream()
                .filter(p -> choices.stream().anyMatch(c -> matches(p.route, c))).toList();
    }
    public Optional<Pipeline> findByRoute(Token actor, Route route) {
        requireReader(actor);
        if (!actor.allows(route.source(), route.scope(), route.target())) return Optional.empty();
        return jdbc.query(
                HEAD + " WHERE p.engine=? AND p.source_id=? AND p.scope_key=? AND p.access_mode=? AND p.target_id=? ORDER BY v.created_at DESC,p.id LIMIT 1",
                PipelineCenter::read,
                route.engine(), route.source(), route.scope(), route.mode().name(), route.target()
        ).stream().findFirst();
    }
    public Optional<Pipeline> findVisibleById(Token actor, String id) {
        try {
            return Optional.of(get(actor, id));
        } catch (ResponseStatusException hiddenOrForbidden) {
            return Optional.empty();
        }
    }
    public boolean existsActivePipelineRecord(String id) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM eda_pipeline WHERE id=? AND active_revision IS NOT NULL",
                Integer.class, id);
        return count != null && count > 0;
    }
    private boolean matches(Route r, Choice c) {
        return r.engine().equals(c.engine()) && r.mode() == c.mode() && r.source().equals(c.source())
                && r.target().equals(c.target()) && (c.scope().equals("*") || r.scope().equals(c.scope()));
    }
    private Pipeline get(Token actor, String id) {
        requireReader(actor);
        var p = jdbc.query(HEAD + " WHERE p.id=?", PipelineCenter::read, id).stream().findFirst().orElseThrow(PipelineCenter::hidden);
        try {
            port(actor, p.route).resolve(actor, p.route);
        } catch (IllegalArgumentException unavailable) {
            // Normalize missing/revoked profile ACLs to 404 to avoid leaking resource existence.
            throw hidden();
        }
        return p;
    }
    public List<Revision> history(Token actor, String id) {
        get(actor, id);
        return jdbc.query("SELECT * FROM eda_pipeline_revision WHERE pipeline_id=? ORDER BY revision DESC",
                (rs, i) -> revision(rs), id);
    }
    private void append(String id, int version, String title, String description, String binding, String action, Token actor) {
        jdbc.update("""
            INSERT INTO eda_pipeline_revision(pipeline_id,revision,title,description,binding_version,action,actor)
            VALUES(?,?,?,?,?,?,?)
            """, id, version, title, description, binding, action, actor.principalId());
    }

    public Pipeline save(Token actor, String existing, Draft draft) {
        require(actor, SOURCE_ADMIN);
        Route r = draft.route;
        if (existing != null) {
            var before = get(actor, existing);
            if (!r.equals(before.route) || before.latest.version != draft.expected) throw conflict();
        } else if (draft.expected != 0) throw conflict();
        String version = port(actor, r).resolve(actor, r);
        String id = existing == null ? UUID.randomUUID().toString() : existing;
        return tx.execute(status -> {
            if (existing == null) {
                if (postgres) {
                    jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)", Object.class, routeLockKey(r));
                }
                Integer count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM eda_pipeline
                    WHERE engine=? AND source_id=? AND scope_key=? AND access_mode=? AND target_id=?
                    """, Integer.class, r.engine(), r.source(), r.scope(), r.mode().name(), r.target());
                if (count != null && count >= MAX_PIPELINES_PER_ROUTE) throw conflict();
                jdbc.update("""
                    INSERT INTO eda_pipeline(id,engine,source_id,scope_key,access_mode,target_id,revision)
                    VALUES(?,?,?,?,?,?,1)
                    """, id, r.engine(), r.source(), r.scope(), r.mode().name(), r.target());
            } else if (jdbc.update("UPDATE eda_pipeline SET revision=revision+1 WHERE id=? AND revision=?",
                    id, draft.expected) != 1) throw conflict();
            append(id, draft.expected + 1, draft.title, draft.description, version, "DRAFT", actor);
            return jdbc.queryForObject(HEAD + " WHERE p.id=?", PipelineCenter::read, id);
        });
    }
    public Pipeline transition(Token actor, String id, int expected, boolean publish) {
        require(actor, SOURCE_ADMIN);
        var p = get(actor, id);
        var last = p.latest;
        if (last.version != expected || (publish ? !last.action.equals("DRAFT") : p.active == null)) throw conflict();
        if (publish) port(actor, p.route).verify(actor, p.route, last.binding);
        int next = Math.addExact(expected, 1);
        return tx.execute(status -> {
            if (jdbc.update("UPDATE eda_pipeline SET revision=?,active_revision=? WHERE id=? AND revision=?",
                    next, publish ? next : null, id, expected) != 1) throw conflict();
            append(id, next, last.title, last.description, last.binding, publish ? "PUBLISHED" : "DISABLED", actor);
            return jdbc.queryForObject(HEAD + " WHERE p.id=?", PipelineCenter::read, id);
        });
    }
    private Run row(ResultSet rs, int i) throws SQLException {
        String nativeId = rs.getString("native_id");
        return new Run(rs.getString("id"), rs.getInt("revision"), rs.getString("actor"),
                rs.getObject("created_at", OffsetDateTime.class),
                new Result(nativeId, rs.getObject("sequence_no", Long.class), nativeId == null ? "UNCONFIRMED" : "SUBMITTED"));
    }
    private Optional<Run> find(String id, String requestId) {
        return jdbc.query("SELECT * FROM eda_pipeline_run WHERE pipeline_id=? AND id=?", this::row, id, requestId)
                .stream().findFirst();
    }
    private void backfillNative(String pipelineId, String requestId, Result result) {
        if (result.nativeId() != null) {
            jdbc.update("UPDATE eda_pipeline_run SET native_id=?,sequence_no=? WHERE pipeline_id=? AND id=? AND native_id IS NULL",
                    result.nativeId(), result.sequence(), pipelineId, requestId);
        }
    }
    public Run start(Token actor, String id, Launch launch) {
        require(actor, INGESTOR);
        require(actor, OPERATOR);
        Pipeline p = get(actor, id);
        if (launch.requestId == null || launch.version < 1) throw new IllegalArgumentException("invalid launch");
        String request = launch.requestId.toString();
        String key = engineKey(id, request);
        var port = port(actor, p.route);
        var prior = find(id, request);
        if (prior.isPresent()) {
            Run run = prior.get();
            if (!run.actor.equals(actor.principalId()) || run.version != launch.version) throw conflict();
            if (run.result.nativeId() != null) {
                Result live = port.inspect(actor, p.route, run.result.nativeId(), run.result.sequence());
                if (port.isTerminal(live.state())) {
                    return new Run(run.id, run.version, run.actor, run.createdAt, live);
                }
                // Non-terminal run (e.g. RESERVED / FROZEN): resume instead of leaving the lane stuck.
                Result resumed = port.recover(actor, p.route, run.actor, key, run.result.nativeId(), run.result.sequence(), RecoveryAction.RESUME);
                return new Run(run.id, run.version, run.actor, run.createdAt, resumed);
            }
            // Previously admitted row without confirmed nativeId: probe/resume existing engine record first.
            Result recovered = port.recover(actor, p.route, run.actor, key, null, null, RecoveryAction.RESUME);
            if (recovered != null) {
                backfillNative(id, request, recovered);
                return new Run(run.id, run.version, run.actor, run.createdAt, recovered);
            }
        }
        if (!Objects.equals(p.active, launch.version)) throw conflict();
        String binding = jdbc.queryForObject("""
                SELECT binding_version FROM eda_pipeline_revision
                WHERE pipeline_id=? AND revision=? AND action='PUBLISHED'
                """, String.class, id, launch.version);
        port.verify(actor, p.route, binding);
        boolean inserted;
        // Admission is ordered against disable/publish. Never hold the SQL lock across external I/O.
        try {
            inserted = Boolean.TRUE.equals(tx.execute(status -> {
                Integer active = jdbc.queryForObject("SELECT active_revision FROM eda_pipeline WHERE id=? FOR UPDATE",
                        Integer.class, id);
                if (!Objects.equals(active, launch.version)) throw conflict();
                var current = find(id, request);
                if (current.isEmpty()) {
                    jdbc.update("INSERT INTO eda_pipeline_run(pipeline_id,id,revision,actor) VALUES(?,?,?,?)",
                            id, request, launch.version, actor.principalId());
                    return true;
                }
                if (!current.get().actor.equals(actor.principalId()) || current.get().version != launch.version)
                    throw conflict();
                return false;
            }));
        } catch (DuplicateKeyException collision) { throw conflict(); }
        Result result;
        try {
            result = port.start(actor, p.route, binding, key);
        } catch (BindingDriftException drift) {
            if (inserted) {
                // Binding drifted strictly before engine reservation; remove placeholder so no orphan UNCONFIRMED row remains.
                jdbc.update("DELETE FROM eda_pipeline_run WHERE pipeline_id=? AND id=? AND native_id IS NULL", id, request);
            }
            throw drift;
        }
        backfillNative(id, request, result);
        return inspect(actor, p, find(id, request).orElseThrow());
    }
    public Run recover(Token actor, String id, String requestId, RecoveryAction action) {
        if (action == null || requestId == null || requestId.isBlank())
            throw new IllegalArgumentException("invalid recovery request");
        require(actor, OPERATOR);
        if (action == RecoveryAction.RESUME) require(actor, INGESTOR);
        Pipeline p = get(actor, id);
        Run run = find(id, requestId).orElseThrow(PipelineCenter::hidden);
        if (action == RecoveryAction.RESUME && !run.actor.equals(actor.principalId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "only initiating principal may resume");
        }
        var port = port(actor, p.route);
        if (action == RecoveryAction.RESUME && run.result.nativeId() == null) {
            if (!Objects.equals(p.active, run.version)) throw conflict();
            String binding = jdbc.queryForObject("""
                    SELECT binding_version FROM eda_pipeline_revision
                    WHERE pipeline_id=? AND revision=? AND action='PUBLISHED'
                    """, String.class, id, run.version);
            port.verify(actor, p.route, binding);
        }
        Result result = port.recover(actor, p.route, run.actor, engineKey(id, requestId),
                run.result.nativeId(), run.result.sequence(), action);
        if (result == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "no engine run found for request");
        }
        backfillNative(id, requestId, result);
        return new Run(run.id, run.version, run.actor, run.createdAt, result);
    }
    private Run inspect(Token actor, Pipeline p, Run run) {
        if (run.result.nativeId() == null) return run;
        var result = port(actor, p.route).inspect(actor, p.route, run.result.nativeId(), run.result.sequence());
        return new Run(run.id, run.version, run.actor, run.createdAt, result);
    }
    public List<Run> runs(Token actor, String id) {
        var p = get(actor, id);
        var recent = jdbc.query("SELECT * FROM eda_pipeline_run WHERE pipeline_id=? ORDER BY created_at DESC LIMIT 10", this::row, id);
        if (recent.isEmpty()) return List.of();
        var refs = recent.stream().map(r -> new RunRef(r.result.nativeId(), r.result.sequence())).toList();
        var live = port(actor, p.route).inspectAll(actor, p.route, refs);
        List<Run> out = new ArrayList<>(recent.size());
        for (int i = 0; i < recent.size(); i++) {
            Run r = recent.get(i);
            out.add(new Run(r.id, r.version, r.actor, r.createdAt, live.get(i)));
        }
        return out;
    }
}
