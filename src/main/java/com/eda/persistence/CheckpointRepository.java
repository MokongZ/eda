package com.eda.persistence;

import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.ExtractionCheckpoint;

import java.util.Optional;

public interface CheckpointRepository {

    Optional<ExtractionCheckpoint> findBy(String dataSourceId, String scopeKey, AccessMode accessMode);

    void save(ExtractionCheckpoint checkpoint);

    int unbindSnapshot(String snapshotId);
}
