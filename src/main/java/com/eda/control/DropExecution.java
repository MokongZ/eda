package com.eda.control;

import com.eda.config.ApiSecurityProperties.Token;
import com.eda.connector.DataSourceConnectorRegistry;
import com.eda.connector.drop.LocalDropConnector;
import com.eda.domain.enums.*;
import com.eda.domain.model.*;
import com.eda.service.ExtractionService;
import com.eda.web.security.ApiAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;

@Component
@ConditionalOnProperty(name = "eda.fixture-mode", havingValue = "true")
final class DropExecution implements ExecutionPort {
    private final ExtractionService service;
    private final DataSourceConnectorRegistry connectors;

    DropExecution(ExtractionService service, DataSourceConnectorRegistry connectors) {
        this.service = service;
        this.connectors = connectors;
    }
    public String id() { return "drop"; }

    public List<Choice> choices(Token actor) {
        return connectors.all().stream().filter(c -> c instanceof LocalDropConnector)
                .flatMap(c -> actor.grants().stream()
                        .filter(g -> actor.allows(c.dataSourceId(), g.scope(), ApiAccess.FIXTURE_TARGET))
                        .map(g -> new Choice(id(), c.dataSourceId(), g.scope(), AccessMode.DROP, ApiAccess.FIXTURE_TARGET)))
                .distinct().toList();
    }
    public String resolve(Token actor, Route r) {
        if (!actor.allows(r.source(), r.scope(), r.target()) || !ApiAccess.FIXTURE_TARGET.equals(r.target())
                || r.mode() != AccessMode.DROP || !(connectors.require(r.source()) instanceof LocalDropConnector))
            throw new IllegalArgumentException("unavailable drop");
        return "drop-full-v1";
    }
    public Result start(Token actor, Route r, String version, String key) {
        verify(actor, r, version);
        var request = new ExtractionRequest(r.source(), new ExtractionScope(r.scope()), ExtractionType.FULL, TriggerType.MANUAL);
        long run = service.submitIdempotent(request, actor.principalId(), "PIPELINE_START", key);
        return new Result(Long.toString(run), null, "REQUESTED");
    }
    private ExtractionRun ownedRun(Route r, String nativeId) {
        long id = Long.parseLong(nativeId);
        var run = service.getRun(id);
        if (run == null || !run.dataSourceId().equals(r.source()) || !run.scopeKey().equals(r.scope())
                || service.targetOf(id).filter(r.target()::equals).isEmpty())
            throw new IllegalArgumentException("run unavailable");
        return run;
    }
    public Result inspect(Token actor, Route r, String nativeId, Long sequence) {
        resolve(actor, r);
        var run = ownedRun(r, nativeId);
        return new Result(nativeId, null, run.status().name());
    }
    @Override
    public List<Result> inspectAll(Token actor, Route r, List<RunRef> refs) {
        if (refs.isEmpty()) return List.of();
        resolve(actor, r);
        return refs.stream().map(ref -> {
            if (ref.nativeId() == null) return new Result(null, null, "UNCONFIRMED");
            return new Result(ref.nativeId(), null, ownedRun(r, ref.nativeId()).status().name());
        }).toList();
    }
    @Override
    public Result recover(Token actor, Route r, String initiatingPrincipal, String key,
                          String nativeId, Long sequence, RecoveryAction action) {
        resolve(actor, r);
        if (nativeId == null) return null;
        var run = ownedRun(r, nativeId);
        return switch (action) {
            case RECONCILE -> new Result(nativeId, null, run.status().name());
            case RESUME -> {
                if (run.status() == ExtractionStatus.FAILED) {
                    var replayed = service.replay(run.id());
                    yield new Result(nativeId, null, replayed.status().name());
                }
                yield new Result(nativeId, null, run.status().name());
            }
            case ABORT -> {
                if (run.status() == ExtractionStatus.FAILED || run.status() == ExtractionStatus.CANCELLED) {
                    var aborted = service.abortFailed(run.id());
                    yield new Result(nativeId, null, aborted.status().name());
                }
                throw new ResponseStatusException(HttpStatus.CONFLICT, "only failed drop runs can be aborted");
            }
            case CANCEL -> throw new ResponseStatusException(HttpStatus.CONFLICT, "drop engine has no pre-freeze reservation");
        };
    }
}
