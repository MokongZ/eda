package com.eda.domain.enums;

public enum ExtractionStatus {
    REQUESTED,
    EXTRACTING,
    SNAPSHOT_READY,
    DIFFING,
    DELIVERING,
    SUCCEEDED,
    FAILED,
    CANCELLED;

    public boolean isTerminal() {
        return this == SUCCEEDED || this == FAILED || this == CANCELLED;
    }
}
