package com.eda.domain.model;

import java.time.Instant;

public record SnapshotMeta(
        String snapshotId,
        long runId,
        String dataSourceId,
        String scopeKey,
        String status,
        String storageLocation,
        String checksum,
        long resourceCount,
        long relationCount,
        String sourceVersion,
        Instant createdAt,
        Instant completedAt) {

    public static SnapshotMeta ready(
            String snapshotId,
            long runId,
            String dataSourceId,
            String scopeKey,
            String storageLocation,
            String checksum,
            long resourceCount,
            long relationCount) {
        Instant now = Instant.now();
        return new SnapshotMeta(
                snapshotId,
                runId,
                dataSourceId,
                scopeKey,
                "READY",
                storageLocation,
                checksum,
                resourceCount,
                relationCount,
                null,
                now,
                now);
    }
}
