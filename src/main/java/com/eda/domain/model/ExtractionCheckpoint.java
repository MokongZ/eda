package com.eda.domain.model;

import com.eda.domain.enums.AccessMode;
import com.eda.domain.enums.CheckpointType;

import java.time.Instant;

/** Per-(dataSourceId, scopeKey, accessMode) baseline checkpoint & concurrency lock. */
public class ExtractionCheckpoint {

    private Long id;
    private final String dataSourceId;
    private final String scopeKey;
    private final AccessMode accessMode;
    private CheckpointType checkpointType;
    private String position;
    private String lastSuccessSnapshotId;
    private String lastAttemptedSnapshotId;
    private Long lastRunId;
    private String status;
    private String errorMessage;
    private Instant updatedAt;

    public ExtractionCheckpoint(String dataSourceId, String scopeKey, AccessMode accessMode) {
        this.dataSourceId = dataSourceId;
        this.scopeKey = scopeKey;
        this.accessMode = accessMode;
        this.checkpointType = CheckpointType.SNAPSHOT;
        this.status = "IDLE";
        this.updatedAt = Instant.now();
    }

    public boolean isRunning() {
        return "RUNNING".equalsIgnoreCase(this.status);
    }

    public Long id() { return id; }
    public void id(Long id) { this.id = id; }
    public String dataSourceId() { return dataSourceId; }
    public String scopeKey() { return scopeKey; }
    public AccessMode accessMode() { return accessMode; }
    public CheckpointType checkpointType() { return checkpointType; }
    public void checkpointType(CheckpointType checkpointType) { this.checkpointType = checkpointType; }
    public String position() { return position; }
    public void position(String position) { this.position = position; }
    public String lastSuccessSnapshotId() { return lastSuccessSnapshotId; }
    public void lastSuccessSnapshotId(String lastSuccessSnapshotId) { this.lastSuccessSnapshotId = lastSuccessSnapshotId; }
    public String lastAttemptedSnapshotId() { return lastAttemptedSnapshotId; }
    public void lastAttemptedSnapshotId(String lastAttemptedSnapshotId) { this.lastAttemptedSnapshotId = lastAttemptedSnapshotId; }
    public Long lastRunId() { return lastRunId; }
    public void lastRunId(Long lastRunId) { this.lastRunId = lastRunId; }
    public String status() { return status; }
    public void status(String status) { this.status = status; }
    public String errorMessage() { return errorMessage; }
    public void errorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public Instant updatedAt() { return updatedAt; }
    public void updatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
