package com.eda.domain.model;

import java.util.Map;

/** Directed link with optional stable external identity. V1 endpoint-only links remain readable. */
public record ExternalRelation(
        String direction,
        String relationType,
        String targetContainerKey,
        String targetExternalId,
        String targetVersion,
        String targetResourceType,
        String relationId,
        String targetVisibility,
        Map<String,String> attributes) {
    public ExternalRelation(String direction,String relationType,String targetContainerKey,
                            String targetExternalId,String targetVersion) {
        this(direction,relationType,targetContainerKey,targetExternalId,targetVersion,null,null,"UNKNOWN",null);
    }

    public ExternalRelation {
        if(targetVisibility==null)targetVisibility="UNKNOWN";
        if(!targetVisibility.equals("VISIBLE")&&!targetVisibility.equals("OUT_OF_SCOPE")&&!targetVisibility.equals("UNKNOWN"))
            throw new IllegalArgumentException("invalid relation visibility");
        if(relationId!=null && relationId.isBlank())throw new IllegalArgumentException("blank link identity");
    }
}
