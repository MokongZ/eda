package com.eda.domain.model;

/** Generic directed relation between an ExternalResource and another resource. */
public record ExternalRelation(
        String direction,
        String relationType,
        String targetContainerKey,
        String targetExternalId,
        String targetVersion) {}
