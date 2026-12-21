package com.eda.domain.model;

import com.eda.domain.enums.ExtractionTaskStatus;

import java.nio.file.Path;

public record ExtractionTask(
        String taskId,
        String dataSourceId,
        ExtractionTaskStatus status,
        Path rawOutputDir,
        String errorMessage) {

    public static ExtractionTask ready(String taskId, String dataSourceId, Path rawOutputDir) {
        return new ExtractionTask(taskId, dataSourceId, ExtractionTaskStatus.SNAPSHOT_READY, rawOutputDir, null);
    }

    public static ExtractionTask running(String taskId, String dataSourceId, Path rawOutputDir) {
        return new ExtractionTask(taskId, dataSourceId, ExtractionTaskStatus.RUNNING, rawOutputDir, null);
    }

    public static ExtractionTask failed(String taskId, String dataSourceId, String errorMessage) {
        return new ExtractionTask(taskId, dataSourceId, ExtractionTaskStatus.FAILED, null, errorMessage);
    }
}
