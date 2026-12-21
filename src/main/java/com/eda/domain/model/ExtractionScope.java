package com.eda.domain.model;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;

/** Generic extraction scope (e.g. project/module/query key + optional parameters). */
public record ExtractionScope(String scopeKey, boolean includeDeleted, Map<String, String> params) {

    public ExtractionScope {
        if (scopeKey == null || scopeKey.isBlank()) {
            throw new IllegalArgumentException("scopeKey must not be blank");
        }
        scopeKey = scopeKey.trim();
        params = params == null ? Collections.emptyMap() : Map.copyOf(params);
    }

    public ExtractionScope(String scopeKey) {
        this(scopeKey, false, Collections.emptyMap());
    }

    public ExtractionScope(String scopeKey, boolean includeDeleted) {
        this(scopeKey, includeDeleted, Collections.emptyMap());
    }

    public String param(String key) {
        return Objects.requireNonNull(params).get(key);
    }
}
