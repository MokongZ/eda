package com.eda.persistence;

import com.eda.domain.model.SnapshotMeta;

import java.util.List;
import java.util.Optional;

public interface SnapshotCatalogRepository {

    boolean saveIfAbsent(SnapshotMeta meta);

    Optional<SnapshotMeta> findById(String snapshotId);

    default List<SnapshotMeta> recent(int limit) { return recent(limit, value -> true); }

    List<SnapshotMeta> recent(int limit, java.util.function.Predicate<SnapshotMeta> visible);

    void deleteById(String snapshotId);
}
