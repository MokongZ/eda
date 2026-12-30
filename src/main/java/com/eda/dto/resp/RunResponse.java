package com.eda.dto.resp;

import com.eda.domain.enums.ExtractionStatus;
import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.ExtractionRun;

import java.time.Instant;
import java.util.List;

public record RunResponse(
        Long id,
        String dataSourceId,
        String scopeKey,
        ExtractionType extractionType,
        TriggerType triggerType,
        String snapshotId,
        String previousSnapshotId,
        Instant startedAt,
        Instant finishedAt,
        ExtractionStatus status,
        long recordsCreated,
        long recordsUpdated,
        long recordsDeleted,
        String errorMessage) {

    public static RunResponse from(ExtractionRun r) {
        return new RunResponse(
                r.id(),
                r.dataSourceId(),
                r.scopeKey(),
                r.extractionType(),
                r.triggerType(),
                r.snapshotId(),
                r.previousSnapshotId(),
                r.startedAt(),
                r.finishedAt(),
                r.status(),
                r.recordsCreated(),
                r.recordsUpdated(),
                r.recordsDeleted(),
                r.errorMessage()==null?null:"FIXTURE_EXECUTION_FAILED");
    }

    public static List<RunResponse> from(List<ExtractionRun> runs) {
        return runs.stream().map(RunResponse::from).toList();
    }
}
