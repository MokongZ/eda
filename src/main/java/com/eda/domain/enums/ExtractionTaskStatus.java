package com.eda.domain.enums;

public enum ExtractionTaskStatus {
    SUBMITTED,
    RUNNING,
    SNAPSHOT_READY,
    FAILED,
    CANCELLED;

    public boolean isTerminal() {
        return this == SNAPSHOT_READY || this == FAILED || this == CANCELLED;
    }
}
