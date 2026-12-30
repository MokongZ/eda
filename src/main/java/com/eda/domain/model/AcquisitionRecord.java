package com.eda.domain.model;

import com.eda.domain.enums.AcquisitionOutcome;
import com.eda.domain.enums.TriggerType;

import java.time.Instant;

public record AcquisitionRecord(
        Long id,
        String dataSourceId,
        String scopeKey,
        TriggerType triggerType,
        AcquisitionOutcome outcome,
        Long runId,
        String message,
        Instant requestedAt,
        String deliveryTargetId) {
    public AcquisitionRecord(Long id,String dataSourceId,String scopeKey,TriggerType triggerType,
                             AcquisitionOutcome outcome,Long runId,String message,Instant requestedAt){
        this(id,dataSourceId,scopeKey,triggerType,outcome,runId,message,requestedAt,null);
    }
}
