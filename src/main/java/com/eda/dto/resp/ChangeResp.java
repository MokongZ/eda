package com.eda.dto.resp;

import com.eda.domain.enums.ChangeSubjectType;
import com.eda.domain.enums.ChangeType;
import com.eda.domain.model.ExternalChange;

public record ChangeResp(
        ChangeSubjectType subjectType,
        ChangeType changeType,
        String resourceType,
        String containerKey,
        String externalId,
        String beforeHash,
        String afterHash,
        String targetResourceType,
        String targetContainerKey,
        String targetExternalId,
        String relationType,
        String relationDirection,
        String relationId,
        String targetVersion,
        String targetVisibility) {

    public static ChangeResp from(ExternalChange c) {
        return new ChangeResp(
                c.subjectType(),
                c.changeType(),
                c.resourceType(),
                c.containerKey(),
                c.externalId(),
                c.beforeHash(),
                c.afterHash(),c.targetResourceType(),c.targetContainerKey(),c.targetExternalId(),
                c.relationType(),c.relationDirection(),c.relationId(),c.targetVersion(),c.targetVisibility());
    }
}
