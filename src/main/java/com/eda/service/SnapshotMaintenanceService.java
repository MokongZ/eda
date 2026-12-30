package com.eda.service;

import com.eda.domain.model.SnapshotMeta;
import com.eda.persistence.CheckpointRepository;
import com.eda.persistence.RunRepository;
import com.eda.exception.ConcurrentExtractionException;
import com.eda.persistence.SnapshotCatalogRepository;
import com.eda.store.SnapshotStore;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

@Service
public class SnapshotMaintenanceService {

    private final SnapshotCatalogRepository catalogRepo;
    private final CheckpointRepository checkpointRepo;
    private final SnapshotStore store;
    private final RunRepository runRepo;

    public SnapshotMaintenanceService(
            SnapshotCatalogRepository catalogRepo,
            CheckpointRepository checkpointRepo,
            SnapshotStore store,
            RunRepository runRepo) {
        this.catalogRepo = catalogRepo;
        this.checkpointRepo = checkpointRepo;
        this.store = store;
        this.runRepo = runRepo;
    }

    public List<SnapshotMeta> recent(int limit, java.util.function.Predicate<SnapshotMeta> visible) {
        return catalogRepo.recent(limit, visible);
    }

    public List<SnapshotMeta> recent(int limit) {
        return catalogRepo.recent(limit);
    }

    public Optional<SnapshotMeta> findById(String snapshotId) {
        return catalogRepo.findById(snapshotId);
    }

    public boolean delete(String snapshotId) {
        synchronized (SnapshotLifecycle.MONITOR) {
            boolean existed = catalogRepo.findById(snapshotId).isPresent() || store.exists(snapshotId);
            if (!existed) {
                return false;
            }
            if (checkpointRepo.referencesSnapshot(snapshotId) || runRepo.referencesSnapshot(snapshotId)) {
                throw new ConcurrentExtractionException("snapshot retained by checkpoint or extraction run; explicit retention/reconciliation required");
            }
            // Keep catalog if physical deletion fails; a later retry can inspect the same catalog.
            store.delete(snapshotId);
            catalogRepo.deleteById(snapshotId);
            return true;
        }
    }
}
