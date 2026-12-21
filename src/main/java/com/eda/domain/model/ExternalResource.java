package com.eda.domain.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Generic external resource record stored in immutable snapshots.
 *
 * <p>Identity key for streaming diff is {@code (containerKey, externalId)}.
 */
public record ExternalResource(
        String containerKey,
        String externalId,
        String resourceType,
        String title,
        String content,
        String parentExternalId,
        boolean deleted,
        Instant createdAt,
        Instant lastModifiedAt,
        Map<String, String> attributes,
        List<ExternalRelation> relations) {}
