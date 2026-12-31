package com.eda.control;

import com.eda.config.ApiSecurityProperties.Token;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.ExtractionScope;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Trusted Spring extensions. Configuration contains logical identifiers only. */
public interface ExecutionPort {
    enum RecoveryAction { RESUME, RECONCILE, CANCEL, ABORT }

    /**
     * Signals binding drift detected strictly BEFORE any engine reservation or side effect.
     * PipelineCenter only cleans up an newly inserted UNCONFIRMED placeholder on this exact exception.
     */
    final class BindingDriftException extends ResponseStatusException {
        public BindingDriftException() {
            super(HttpStatus.CONFLICT, "binding changed; save and publish a fresh draft");
        }
    }

    record Route(String engine, String source, String scope, AccessMode mode, String target) {
        public Route {
            if (!valid(engine, 40) || !valid(source, 128) || !valid(scope, 256)
                    || !valid(target, 128) || mode == null) throw new IllegalArgumentException("invalid route");
        }
        private static boolean valid(String value, int max) {
            return ExtractionScope.isCanonical(value) && value.length() <= max && !value.equals("*");
        }
    }
    record Choice(String engine, String source, String scope, AccessMode mode, String target) {}
    record RunRef(String nativeId, Long sequence) {}
    record Result(String nativeId, Long sequence, String state) {}

    String id();
    List<Choice> choices(Token actor);
    String resolve(Token actor, Route route);
    Result start(Token actor, Route route, String version, String key);
    Result inspect(Token actor, Route route, String nativeId, Long sequence);

    default List<Result> inspectAll(Token actor, Route route, List<RunRef> refs) {
        return refs.stream().map(ref -> ref.nativeId() == null
                ? new Result(null, ref.sequence(), "UNCONFIRMED")
                : inspect(actor, route, ref.nativeId(), ref.sequence())).toList();
    }

    /**
     * Engine-specific controlled recovery for an already admitted run.
     * Returns null only when nativeId is absent and the engine confirms no record exists for (initiatingPrincipal, key).
     */
    default Result recover(Token actor, Route route, String initiatingPrincipal, String key,
                           String nativeId, Long sequence, RecoveryAction action) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "recovery not supported for engine " + id());
    }

    default boolean isTerminal(String state) {
        return "FINISHED".equals(state) || "ABORTED".equals(state)
                || "COMPLETED".equals(state) || "CANCELLED".equals(state)
                || "HISTORICAL".equals(state);
    }

    default void verify(Token actor, Route route, String version) {
        if (!resolve(actor, route).equals(version)) throw new BindingDriftException();
    }
}
