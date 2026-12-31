package com.eda.mvp;

import com.eda.config.ApiSecurityProperties.Role;
import com.eda.config.ApiSecurityProperties.Token;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class MvpAuth {
    private MvpAuth() {}

    static void requireReader(Token actor) {
        if (!actor.roles().contains(Role.OBSERVER) && !actor.roles().contains(Role.OPERATOR)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "reader role required");
        }
    }

    static void requireObserver(Token actor) {
        if (!actor.roles().contains(Role.OBSERVER)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "OBSERVER role required");
        }
    }

    static void requireAdmin(Token actor) {
        if (!actor.roles().contains(Role.SOURCE_ADMIN)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "SOURCE_ADMIN role required");
        }
        requireReader(actor);
    }

    static boolean allowsSourceScope(Token actor, String sourceId, String scopeKey) {
        return actor.grants().stream().anyMatch(g ->
                ("*".equals(g.source()) || g.source().equals(sourceId))
                        && ("*".equals(g.scope()) || g.scope().equals(scopeKey)));
    }

    static void requireSourceScope(Token actor, String sourceId, String scopeKey) {
        if (!allowsSourceScope(actor, sourceId, scopeKey)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "resource not found");
        }
    }

    static void requireRoute(Token actor, String sourceId, String scopeKey, String targetId) {
        if (!actor.allows(sourceId, scopeKey, targetId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "resource not found");
        }
    }
}
