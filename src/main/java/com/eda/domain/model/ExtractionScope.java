package com.eda.domain.model;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;

/** Generic extraction scope (e.g. project/module/query key + optional parameters). */
public record ExtractionScope(String scopeKey, boolean includeDeleted, Map<String, String> params) {

    public ExtractionScope {
        if (!isCanonical(scopeKey)) {
            throw new IllegalArgumentException("scopeKey must be canonical and nonblank");
        }
        params = params == null ? Collections.emptyMap() : Map.copyOf(params);
    }

    public ExtractionScope(String scopeKey) {
        this(scopeKey, false, Collections.emptyMap());
    }

    public ExtractionScope(String scopeKey, boolean includeDeleted) {
        this(scopeKey, includeDeleted, Collections.emptyMap());
    }

    public static boolean isCanonical(String value) {
        return value != null && !value.isBlank()
                && value.equals(value.trim()) && value.equals(value.strip())
                && value.codePoints().noneMatch(cp -> Character.isISOControl(cp) || cp>=0xD800 && cp<=0xDFFF);
    }

    public String param(String key) {
        return Objects.requireNonNull(params).get(key);
    }
}
