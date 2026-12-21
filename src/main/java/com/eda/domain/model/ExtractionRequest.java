package com.eda.domain.model;

import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;

public record ExtractionRequest(
        String dataSourceId,
        ExtractionScope scope,
        ExtractionType type,
        TriggerType triggerType) {

    public ExtractionRequest {
        if (dataSourceId == null || dataSourceId.isBlank()) {
            throw new IllegalArgumentException("dataSourceId must not be blank");
        }
        if (scope == null) {
            throw new IllegalArgumentException("scope must not be null");
        }
        type = type == null ? ExtractionType.FULL : type;
        triggerType = triggerType == null ? TriggerType.MANUAL : triggerType;
    }
}
