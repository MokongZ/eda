package com.eda.dto.resp;

import com.eda.domain.model.SnapshotMeta;

import java.time.Instant;

public record SnapshotResp(
        String snapshotId,
        long runId,
        String dataSourceId,
        String scopeKey,
        String status,
        String checksum,
        long resourceCount,
        long relationCount,
        Instant createdAt,
        Instant completedAt) {

    public static SnapshotResp from(SnapshotMeta m) {
        return new SnapshotResp(
                m.snapshotId(),
                m.runId(),
                m.dataSourceId(),
                m.scopeKey(),
                m.status(),
                m.checksum(),
                m.resourceCount(),
                m.relationCount(),
                m.createdAt(),
                m.completedAt());
    }
}
