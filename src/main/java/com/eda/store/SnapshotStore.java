package com.eda.store;

import com.eda.domain.model.ExternalResource;
import com.eda.domain.model.SnapshotMeta;

import java.nio.file.Path;
import java.util.Iterator;

/** Immutable snapshot store contract. */
public interface SnapshotStore {

    /** Validate and ingest a raw snapshot directory into immutable storage. */
    SnapshotMeta ingest(Path rawDir, long runId, String dataSourceId, String scopeKey);

    /** Stream all resources in deterministic identity order {@code (containerKey, externalId)}. */
    Iterator<ExternalResource> resources(String snapshotId);

    boolean exists(String snapshotId);

    Path location(String snapshotId);

    void delete(String snapshotId);
}
