package com.eda.persistence;

import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.ExtractionCheckpoint;

import java.util.Optional;

public interface CheckpointRepository {

    Optional<ExtractionCheckpoint> findBy(String dataSourceId, String scopeKey, AccessMode accessMode);

    void save(ExtractionCheckpoint checkpoint);

    /** Claim an IDLE checkpoint atomically; the unique key handles first-run races. */
    Optional<ExtractionCheckpoint> claim(String dataSourceId, String scopeKey, AccessMode accessMode, long runId);

    void ensureExists(String source,String scope,AccessMode mode);
    Optional<ExtractionCheckpoint> claimExisting(String source,String scope,AccessMode mode,long runId);

    /** Update only while this run owns the checkpoint. */
    boolean saveOwned(ExtractionCheckpoint checkpoint, long runId);

    /** Invoke only after obtaining the authoritative pending lane epoch for this same run. */
    Optional<ExtractionCheckpoint> adoptRunning(String source,String scope,AccessMode mode,long runId);

    boolean referencesSnapshot(String snapshotId);

    int unbindSnapshot(String snapshotId);
}
