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
        String payloadRef,
        String targetContainerKey,
        String relationDirection,
        String relationId,
        String targetVersion,
        String targetVisibility) {

    public ExternalChange(ChangeSubjectType subjectType, ChangeType changeType, String resourceType,
                          String containerKey, String externalId, String targetResourceType,
                          String targetExternalId, String relationType, String beforeHash, String afterHash,
                          String payloadRef) {
        this(subjectType,changeType,resourceType,containerKey,externalId,targetResourceType,targetExternalId,
                relationType,beforeHash,afterHash,payloadRef,null,null,null,null,null);
    }

    public static ExternalChange ofRelation(ChangeType type, ExternalResource owner, ExternalRelation relation,
                                            String before, String after) {
        return new ExternalChange(ChangeSubjectType.RELATION,type,owner.resourceType(),owner.containerKey(),owner.externalId(),
                relation.targetResourceType(),relation.targetExternalId(),relation.relationType(),before,after,null,
                relation.targetContainerKey(),relation.direction(),relation.relationId(),relation.targetVersion(),relation.targetVisibility());
    }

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
