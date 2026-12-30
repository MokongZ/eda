package com.eda.persistence.mybatis;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.enums.CheckpointType;
import com.eda.domain.model.ExtractionCheckpoint;
import com.eda.persistence.CheckpointRepository;
import com.eda.persistence.entity.CheckpointEntity;
import com.eda.persistence.mapper.CheckpointMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

@Repository
public class MybatisCheckpointRepository implements CheckpointRepository {

    private final CheckpointMapper mapper;

    public MybatisCheckpointRepository(CheckpointMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public Optional<ExtractionCheckpoint> findBy(
            String dataSourceId, String scopeKey, AccessMode accessMode) {
        CheckpointEntity e =
                mapper.selectOne(
                        new LambdaQueryWrapper<CheckpointEntity>()
                                .eq(CheckpointEntity::getDataSourceId, dataSourceId)
                                .eq(CheckpointEntity::getScopeKey, scopeKey)
                                .eq(CheckpointEntity::getAccessMode, accessMode.name()));
        return Optional.ofNullable(e).map(this::toDomain);
    }

    @Override
    public void save(ExtractionCheckpoint cp) {
        cp.updatedAt(Instant.now());
        CheckpointEntity e = toEntity(cp);
        if (e.getId() == null) {
            mapper.insert(e);
            cp.id(e.getId());
        } else {
            mapper.updateById(e);
        }
    }

    @Override
    public Optional<ExtractionCheckpoint> claim(String dataSourceId, String scopeKey, AccessMode mode, long runId) {
        ensureExists(dataSourceId,scopeKey,mode);
        return claimExisting(dataSourceId,scopeKey,mode,runId);
    }

    @Override
    public void ensureExists(String dataSourceId,String scopeKey,AccessMode mode) {
        if (findBy(dataSourceId, scopeKey, mode).isEmpty()) {
            try {
                save(new ExtractionCheckpoint(dataSourceId, scopeKey, mode));
            } catch (DuplicateKeyException race) {
                // A concurrent worker initialized the unique checkpoint row.
                // Claim is invoked outside a surrounding transaction.
            }
        }
    }

    @Override
    public Optional<ExtractionCheckpoint> claimExisting(String dataSourceId,String scopeKey,AccessMode mode,long runId) {
        int updated = mapper.update(null, new LambdaUpdateWrapper<CheckpointEntity>()
                .eq(CheckpointEntity::getDataSourceId, dataSourceId)
                .eq(CheckpointEntity::getScopeKey, scopeKey)
                .eq(CheckpointEntity::getAccessMode, mode.name())
                .eq(CheckpointEntity::getStatus, "IDLE")
                .set(CheckpointEntity::getStatus, "RUNNING")
                .set(CheckpointEntity::getLastRunId, runId)
                .set(CheckpointEntity::getErrorMessage, null)
                .set(CheckpointEntity::getUpdatedAt, OffsetDateTime.now(ZoneOffset.UTC)));
        return updated == 1 ? findBy(dataSourceId, scopeKey, mode) : Optional.empty();
    }

    @Override
    public boolean saveOwned(ExtractionCheckpoint cp, long runId) {
        return mapper.update(null, new LambdaUpdateWrapper<CheckpointEntity>()
                .eq(CheckpointEntity::getId, cp.id())
                .eq(CheckpointEntity::getLastRunId, runId)
                .eq(CheckpointEntity::getStatus, "RUNNING")
                .set(CheckpointEntity::getLastSuccessSnapshotId, cp.lastSuccessSnapshotId())
                .set(CheckpointEntity::getLastAttemptedSnapshotId, cp.lastAttemptedSnapshotId())
                .set(CheckpointEntity::getStatus, cp.status())
                .set(CheckpointEntity::getErrorMessage, cp.errorMessage())
                .set(CheckpointEntity::getPosition, cp.position())
                .set(CheckpointEntity::getUpdatedAt, OffsetDateTime.now(ZoneOffset.UTC))) == 1;
    }

    @Override
    public Optional<ExtractionCheckpoint> adoptRunning(String source,String scope,AccessMode mode,long runId) {
        return findBy(source,scope,mode).filter(cp->cp.isRunning() && java.util.Objects.equals(cp.lastRunId(),runId));
    }

    @Override
    public boolean referencesSnapshot(String snapshotId) {
        return mapper.selectCount(new LambdaQueryWrapper<CheckpointEntity>()
                .and(w -> w.eq(CheckpointEntity::getLastSuccessSnapshotId, snapshotId)
                        .or().eq(CheckpointEntity::getLastAttemptedSnapshotId, snapshotId))) > 0;
    }

    @Override
    public int unbindSnapshot(String snapshotId) {
        return mapper.update(
                null,
                new LambdaUpdateWrapper<CheckpointEntity>()
                        .eq(CheckpointEntity::getLastSuccessSnapshotId, snapshotId)
                        .set(CheckpointEntity::getLastSuccessSnapshotId, null)
                        .set(CheckpointEntity::getUpdatedAt, OffsetDateTime.now(ZoneOffset.UTC)));
    }

    private CheckpointEntity toEntity(ExtractionCheckpoint cp) {
        CheckpointEntity e = new CheckpointEntity();
        e.setId(cp.id());
        e.setDataSourceId(cp.dataSourceId());
        e.setScopeKey(cp.scopeKey());
        e.setAccessMode(cp.accessMode().name());
        e.setCheckpointType(cp.checkpointType().name());
        e.setPosition(cp.position());
        e.setLastSuccessSnapshotId(cp.lastSuccessSnapshotId());
        e.setLastAttemptedSnapshotId(cp.lastAttemptedSnapshotId());
        e.setLastRunId(cp.lastRunId());
        e.setStatus(cp.status());
        e.setErrorMessage(cp.errorMessage());
        e.setUpdatedAt(cp.updatedAt() == null ? OffsetDateTime.now(ZoneOffset.UTC) : cp.updatedAt().atOffset(ZoneOffset.UTC));
        return e;
    }

    private ExtractionCheckpoint toDomain(CheckpointEntity e) {
        ExtractionCheckpoint cp =
                new ExtractionCheckpoint(
                        e.getDataSourceId(),
                        e.getScopeKey(),
                        AccessMode.valueOf(e.getAccessMode()));
        cp.id(e.getId());
        cp.checkpointType(CheckpointType.valueOf(e.getCheckpointType()));
        cp.position(e.getPosition());
        cp.lastSuccessSnapshotId(e.getLastSuccessSnapshotId());
        cp.lastAttemptedSnapshotId(e.getLastAttemptedSnapshotId());
        cp.lastRunId(e.getLastRunId());
        cp.status(e.getStatus());
        cp.errorMessage(e.getErrorMessage());
        if (e.getUpdatedAt() != null) {
            cp.updatedAt(e.getUpdatedAt().toInstant());
        }
        return cp;
    }
}
