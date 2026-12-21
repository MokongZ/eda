package com.eda.dto.req;

import com.eda.connector.drop.LocalDropConnector;
import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.ExtractionRequest;
import com.eda.domain.model.ExtractionScope;

import java.util.Map;

public record RunRequest(
        String dataSourceId,
        String scopeKey,
        boolean includeDeleted,
        Map<String, String> params,
        ExtractionType type,
        TriggerType triggerType) {

    public ExtractionRequest toDomain() {
        String ds =
                (dataSourceId == null || dataSourceId.isBlank())
                        ? LocalDropConnector.DEFAULT_DATA_SOURCE_ID
                        : dataSourceId.trim();
        return new ExtractionRequest(
                ds,
                new ExtractionScope(scopeKey, includeDeleted, params),
                type == null ? ExtractionType.FULL : type,
                triggerType == null ? TriggerType.MANUAL : triggerType);
    }
}
