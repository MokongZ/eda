package com.eda.service;

import com.eda.domain.model.SnapshotMeta;
import com.eda.persistence.CheckpointRepository;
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

    public SnapshotMaintenanceService(
            SnapshotCatalogRepository catalogRepo,
            CheckpointRepository checkpointRepo,
            SnapshotStore store) {
        this.catalogRepo = catalogRepo;
        this.checkpointRepo = checkpointRepo;
        this.store = store;
    }

    public List<SnapshotMeta> recent(int limit) {
        return catalogRepo.recent(limit);
    }

    public Optional<SnapshotMeta> findById(String snapshotId) {
        return catalogRepo.findById(snapshotId);
    }

    public boolean delete(String snapshotId) {
        boolean existed = catalogRepo.findById(snapshotId).isPresent() || store.exists(snapshotId);
        if (!existed) {
            return false;
        }
        checkpointRepo.unbindSnapshot(snapshotId);
        catalogRepo.deleteById(snapshotId);
        store.delete(snapshotId);
        return true;
    }
}
