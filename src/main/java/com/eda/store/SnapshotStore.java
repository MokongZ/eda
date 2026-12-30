package com.eda.store;

import com.eda.domain.model.ExternalResource;
import com.eda.domain.model.SnapshotMeta;

import java.nio.file.Path;
import java.util.Iterator;

/** Immutable snapshot store contract. */
public interface SnapshotStore {

    /** Validate and ingest a raw snapshot directory into immutable storage. */
    SnapshotMeta ingest(Path rawDir, long runId, String dataSourceId, String scopeKey);

    /** Stream resources in deterministic identity order (containerKey, externalId, resourceType). */
    Iterator<ExternalResource> resources(String snapshotId);

    interface ResourceCursor extends Iterator<ExternalResource>, AutoCloseable {
        @Override void close();
    }

    /** Prefer this method and try-with-resources so interrupted consumers release staging resources. */
    default ResourceCursor openResources(String snapshotId) {
        Iterator<ExternalResource> iterator=resources(snapshotId);
        if(iterator instanceof ResourceCursor cursor)return cursor;
        return new ResourceCursor() {
            @Override public boolean hasNext(){return iterator.hasNext();}
            @Override public ExternalResource next(){return iterator.next();}
            @Override public void close(){}
        };
    }

    boolean exists(String snapshotId);

    Path location(String snapshotId);

    void delete(String snapshotId);
}
