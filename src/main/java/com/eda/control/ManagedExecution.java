package com.eda.control;

import com.eda.config.ApiSecurityProperties.Token;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.platform.JdbcPlatformLedger;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.platform.PlatformResumeCoordinatorV2.Mode;
import com.eda.platform.PlatformRunServiceV2;
import com.eda.platform.PlatformRunServiceV2.RunView;
import com.eda.product.ManagedPlatformRegistry;
import com.eda.web.security.ApiAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import java.util.Optional;
import static com.eda.domain.enums.AccessMode.valueOf;

@Component
@ConditionalOnProperty(prefix = "eda.platform-v2", name = {"enabled", "managed-registry"}, havingValue = "true")
final class ManagedExecution implements ExecutionPort {
    private final ManagedPlatformRegistry registry;
    private final JdbcPlatformLedger ledger;

    ManagedExecution(ManagedPlatformRegistry registry, JdbcPlatformLedger ledger) {
        this.registry = registry;
        this.ledger = ledger;
    }
    public String id() { return "platform-v2"; }

    public List<Choice> choices(Token actor) {
        return registry.list(actor.principalId(), s -> actor.allows(s.sourceId(), s.scopeKey(), s.targetId()))
                .stream().map(r -> new Choice(id(), r.source(), r.scope(), valueOf(r.mode()), r.target())).toList();
    }
    private Selection selection(Route r) { return new Selection(r.source(), r.scope(), r.mode(), r.target()); }

    private String version(Catalog catalog, Token actor, Selection selection) {
        Principal principal = ApiAccess.principal(actor, selection);
        Permission perm = principal.grants().stream().map(Grant::permission)
                .filter(p -> p == Permission.OBSERVE || p == Permission.ABORT || p == Permission.PLAN)
                .findFirst().orElse(Permission.OBSERVE);
        Binding b = catalog.authorize(principal, selection, perm);
        var digest = new ReceiverProtocol.Digester("eda-control-binding-v1");
        digest.add(b.route().laneId());
        digest.add(b.sourceVersion());
        digest.add(b.targetVersion());
        digest.add(b.mappingVersion());
        return digest.finish();
    }
    public String resolve(Token actor, Route r) {
        Selection s = selection(r);
        return version(registry.catalogForRoute(actor.principalId(), s, null), actor, s);
    }
    private Result result(RunView run) {
        return new Result(run.runId(), run.sequence(), run.terminalKind() == null ? run.state() : run.terminalKind());
    }
    public Result start(Token actor, Route r, String expected, String key) {
        Selection s = selection(r);
        Catalog catalog = registry.catalogForRoute(actor.principalId(), s, null);
        if (!version(catalog, actor, s).equals(expected)) throw new BindingDriftException();
        var service = new PlatformRunServiceV2(catalog, ledger);
        var run = service.accept(s, key, () -> ApiAccess.principal(actor, s));
        // Do not guess or issue a second acceptance after an uncertain response.
        if (!"FROZEN".equals(run.state())) return result(run);
        return result(service.resume(s, run.runId(), run.sequence(), Mode.EXECUTE, () -> ApiAccess.principal(actor, s)));
    }
    private Result inspectOne(PlatformRunServiceV2 service, Principal p, Selection s,
                              String nativeId, Long sequence, Optional<RunView> cachedPending) {
        if (nativeId == null || sequence == null) return new Result(nativeId, sequence, "UNCONFIRMED");
        if (p.grants().contains(new Grant(s, Permission.OBSERVE))) {
            return result(service.status(s, nativeId, sequence, () -> p));
        }
        if (!p.grants().contains(new Grant(s, Permission.ABORT))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "insufficient role to inspect run");
        }
        // Operator-only callers (without OBSERVER) never receive forged OBSERVE grants:
        // only the lane's active pending request is exposed live; older rows stay HISTORICAL.
        if (cachedPending.isPresent()
                && cachedPending.get().runId().equals(nativeId)
                && cachedPending.get().sequence() == sequence) {
            return result(cachedPending.get());
        }
        return new Result(nativeId, sequence, "HISTORICAL");
    }
    public Result inspect(Token actor, Route r, String nativeId, Long sequence) {
        Selection s = selection(r);
        var service = new PlatformRunServiceV2(registry.catalogForRoute(actor.principalId(), s, null), ledger);
        Principal p = ApiAccess.principal(actor, s);
        Optional<RunView> pending = p.grants().contains(new Grant(s, Permission.OBSERVE))
                ? Optional.empty() : service.pendingRequest(s, () -> p);
        return inspectOne(service, p, s, nativeId, sequence, pending);
    }
    @Override
    public List<Result> inspectAll(Token actor, Route r, List<RunRef> refs) {
        if (refs.isEmpty()) return List.of();
        Selection s = selection(r);
        // Single catalog build per listing avoids N+1 route scans and mapping recompilations.
        var service = new PlatformRunServiceV2(registry.catalogForRoute(actor.principalId(), s, null), ledger);
        Principal p = ApiAccess.principal(actor, s);
        Optional<RunView> pending = p.grants().contains(new Grant(s, Permission.OBSERVE))
                ? Optional.empty() : service.pendingRequest(s, () -> p);
        return refs.stream().map(ref -> inspectOne(service, p, s, ref.nativeId(), ref.sequence(), pending)).toList();
    }
    @Override
    public Result recover(Token actor, Route r, String initiatingPrincipal, String key,
                          String nativeId, Long sequence, RecoveryAction action) {
        Selection s = selection(r);
        Catalog activeCatalog = registry.catalogForRoute(actor.principalId(), s, null);
        var activeService = new PlatformRunServiceV2(activeCatalog, ledger);
        Principal p = ApiAccess.principal(actor, s);
        RunView current;
        if (nativeId != null && sequence != null) {
            if (p.grants().contains(new Grant(s, Permission.OBSERVE))) {
                current = activeService.status(s, nativeId, sequence, () -> p);
            } else {
                var pending = activeService.pendingRequest(s, () -> p);
                if (pending.isPresent() && pending.get().runId().equals(nativeId) && pending.get().sequence() == sequence) {
                    current = pending.get();
                } else if (action == RecoveryAction.RECONCILE) {
                    return new Result(nativeId, sequence, "HISTORICAL");
                } else {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "run is not an active pending request");
                }
            }
        } else {
            // Exact lookup by (initiatingPrincipal, key); auth failures propagate instead of being swallowed.
            var found = activeService.findByKeyForRecovery(s, initiatingPrincipal, key, () -> p);
            if (found.isEmpty()) return null;
            current = found.get();
        }
        if ("TERMINAL".equals(current.state()) || "CANCELLED".equals(current.state())) {
            return result(current);
        }
        return switch (action) {
            case RECONCILE -> {
                if ("FROZEN".equals(current.state())) {
                    var historical = new PlatformRunServiceV2(
                            registry.catalogForRoute(actor.principalId(), s, current.sequence()), ledger);
                    yield result(historical.resume(s, current.runId(), current.sequence(), Mode.RECONCILE,
                            () -> ApiAccess.principal(actor, s)));
                }
                yield result(current);
            }
            case RESUME -> {
                RunView working = current;
                if ("RESERVED".equals(working.state())) {
                    working = activeService.accept(s, key, () -> ApiAccess.principal(actor, s));
                }
                if ("FROZEN".equals(working.state())) {
                    var historical = new PlatformRunServiceV2(
                            registry.catalogForRoute(actor.principalId(), s, working.sequence()), ledger);
                    yield result(historical.resume(s, working.runId(), working.sequence(), Mode.EXECUTE,
                            () -> ApiAccess.principal(actor, s)));
                }
                yield result(working);
            }
            case CANCEL -> {
                if (!"RESERVED".equals(current.state()))
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "only RESERVED requests can be cancelled");
                yield result(activeService.cancel(s, current.runId(), current.sequence(), () -> ApiAccess.principal(actor, s)));
            }
            case ABORT -> {
                if (!"FROZEN".equals(current.state()))
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "only FROZEN requests can be aborted");
                var historical = new PlatformRunServiceV2(
                        registry.catalogForRoute(actor.principalId(), s, current.sequence()), ledger);
                yield result(historical.resume(s, current.runId(), current.sequence(), Mode.ABORT,
                        () -> ApiAccess.principal(actor, s)));
            }
        };
    }
}
