package com.eda.domain.model;

import com.eda.domain.enums.ChangeSubjectType;
import com.eda.domain.enums.ChangeType;

/** Change event emitted by SnapshotDiffDetector. */
public record ExternalChange(
        ChangeSubjectType subjectType,
        ChangeType changeType,
        String resourceType,
        String containerKey,
        String externalId,
        String targetResourceType,
        String targetExternalId,
        String relationType,
        String beforeHash,
        String afterHash,
        String payloadRef) {

    public static ExternalChange ofResource(
            ChangeType changeType, ExternalResource resource, String beforeHash, String afterHash) {
        return new ExternalChange(
                ChangeSubjectType.RESOURCE,
                changeType,
                resource.resourceType(),
                resource.containerKey(),
                resource.externalId(),
                null,
                null,
                null,
                beforeHash,
                afterHash,
                null);
    }
}
