package com.eda.domain.model;

import com.eda.domain.enums.ExtractionStatus;
import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;

import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.Set;

/** ExtractionRun aggregate root with explicit state machine transitions. */
public class ExtractionRun {

    private static final Map<ExtractionStatus, Set<ExtractionStatus>> ALLOWED =
            new EnumMap<>(ExtractionStatus.class);

    static {
        ALLOWED.put(
                ExtractionStatus.REQUESTED,
                Set.of(ExtractionStatus.EXTRACTING, ExtractionStatus.FAILED, ExtractionStatus.CANCELLED));
        ALLOWED.put(
                ExtractionStatus.EXTRACTING,
                Set.of(ExtractionStatus.SNAPSHOT_READY, ExtractionStatus.FAILED, ExtractionStatus.CANCELLED));
        ALLOWED.put(
                ExtractionStatus.SNAPSHOT_READY,
                Set.of(ExtractionStatus.DIFFING, ExtractionStatus.FAILED, ExtractionStatus.CANCELLED));
        ALLOWED.put(
                ExtractionStatus.DIFFING,
                Set.of(ExtractionStatus.DELIVERING, ExtractionStatus.FAILED, ExtractionStatus.CANCELLED));
        ALLOWED.put(
                ExtractionStatus.DELIVERING,
                Set.of(ExtractionStatus.SUCCEEDED, ExtractionStatus.FAILED, ExtractionStatus.CANCELLED));
        ALLOWED.put(
                ExtractionStatus.FAILED,
                Set.of(ExtractionStatus.SNAPSHOT_READY, ExtractionStatus.EXTRACTING));
        ALLOWED.put(
                ExtractionStatus.CANCELLED,
                Set.of(ExtractionStatus.SNAPSHOT_READY, ExtractionStatus.EXTRACTING));
        ALLOWED.put(ExtractionStatus.SUCCEEDED, Set.of());
    }

    private Long id;
    private final String dataSourceId;
    private final String scopeKey;
    private final ExtractionType extractionType;
    private final TriggerType triggerType;
    private String snapshotId;
    private String previousSnapshotId;
    private Instant startedAt;
    private Instant finishedAt;
    private ExtractionStatus status;
    private long recordsCreated;
    private long recordsUpdated;
    private long recordsDeleted;
    private String errorMessage;

    public ExtractionRun(
            String dataSourceId,
            String scopeKey,
            ExtractionType extractionType,
            TriggerType triggerType) {
        this.dataSourceId = dataSourceId;
        this.scopeKey = scopeKey;
        this.extractionType = extractionType;
        this.triggerType = triggerType;
        this.startedAt = Instant.now();
        this.status = ExtractionStatus.REQUESTED;
    }

    public void transitionTo(ExtractionStatus next) {
        Set<ExtractionStatus> allowed = ALLOWED.getOrDefault(this.status, Set.of());
        if (!allowed.contains(next)) {
            throw new IllegalStateException("illegal transition: " + this.status + " -> " + next);
        }
        this.status = next;
        if (next.isTerminal()) {
            this.finishedAt = Instant.now();
        } else {
            this.finishedAt = null;
            this.errorMessage = null;
        }
    }

    public void fail(String message) {
        this.status = ExtractionStatus.FAILED;
        this.errorMessage = message;
        this.finishedAt = Instant.now();
    }

    public void recordStats(long created, long updated, long deleted) {
        this.recordsCreated = created;
        this.recordsUpdated = updated;
        this.recordsDeleted = deleted;
    }

    public void restoreState(
            Long id,
            ExtractionStatus status,
            Instant startedAt,
            Instant finishedAt,
            String snapshotId,
            String previousSnapshotId,
            long created,
            long updated,
            long deleted,
            String errorMessage) {
        this.id = id;
        this.status = status;
        this.startedAt = startedAt != null ? startedAt : this.startedAt;
        this.finishedAt = finishedAt;
        this.snapshotId = snapshotId;
        this.previousSnapshotId = previousSnapshotId;
        this.recordsCreated = created;
        this.recordsUpdated = updated;
        this.recordsDeleted = deleted;
        this.errorMessage = errorMessage;
    }

    public Long id() { return id; }
    public void id(Long id) { this.id = id; }
    public String dataSourceId() { return dataSourceId; }
    public String scopeKey() { return scopeKey; }
    public ExtractionType extractionType() { return extractionType; }
    public TriggerType triggerType() { return triggerType; }
    public String snapshotId() { return snapshotId; }
    public void snapshotId(String snapshotId) { this.snapshotId = snapshotId; }
    public String previousSnapshotId() { return previousSnapshotId; }
    public void previousSnapshotId(String previousSnapshotId) { this.previousSnapshotId = previousSnapshotId; }
    public Instant startedAt() { return startedAt; }
    public Instant finishedAt() { return finishedAt; }
    public ExtractionStatus status() { return status; }
    public long recordsCreated() { return recordsCreated; }
    public long recordsUpdated() { return recordsUpdated; }
    public long recordsDeleted() { return recordsDeleted; }
    public String errorMessage() { return errorMessage; }
}
