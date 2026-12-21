package com.eda.persistence;

import com.eda.domain.model.SnapshotMeta;

import java.util.List;
import java.util.Optional;

public interface SnapshotCatalogRepository {

    boolean saveIfAbsent(SnapshotMeta meta);

    Optional<SnapshotMeta> findById(String snapshotId);

    List<SnapshotMeta> recent(int limit);

    void deleteById(String snapshotId);
}
