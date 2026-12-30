package com.eda.persistence.mybatis;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.eda.domain.enums.ExtractionStatus;
import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.ExtractionRun;
import com.eda.persistence.RunRepository;
import com.eda.persistence.entity.RunEntity;
import com.eda.persistence.mapper.RunMapper;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

@Repository
public class MybatisRunRepository implements RunRepository {

    private final RunMapper mapper;

    public MybatisRunRepository(RunMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void insert(ExtractionRun run) {
        RunEntity e = toEntity(run);
        mapper.insert(e);
        run.id(e.getId());
    }

    @Override
    public void update(ExtractionRun run) {
        RunEntity e = toEntity(run);
        int updated = mapper.update(null, new LambdaUpdateWrapper<RunEntity>()
                .eq(RunEntity::getId, e.getId())
                .set(RunEntity::getSnapshotId, e.getSnapshotId())
                .set(RunEntity::getPreviousSnapshotId, e.getPreviousSnapshotId())
                .set(RunEntity::getFinishedAt, e.getFinishedAt())
                .set(RunEntity::getStatus, e.getStatus())
                .set(RunEntity::getRecordsCreated, e.getRecordsCreated())
                .set(RunEntity::getRecordsUpdated, e.getRecordsUpdated())
                .set(RunEntity::getRecordsDeleted, e.getRecordsDeleted())
                .set(RunEntity::getErrorMessage, e.getErrorMessage()));
        if (updated != 1) {
            throw new IllegalStateException("extraction run missing during update");
        }
    }

    @Override
    public Optional<ExtractionRun> findById(long id) {
        return Optional.ofNullable(mapper.selectById(id)).map(this::toDomain);
    }

    @Override
    public List<ExtractionRun> recent(int limit, java.util.function.Predicate<ExtractionRun> visible) {
        return RecentPage.<RunEntity, ExtractionRun>collect(limit, cursor -> {
            var query = new LambdaQueryWrapper<RunEntity>()
                    .orderByDesc(RunEntity::getId);
            if (cursor != null) query.lt(RunEntity::getId, cursor.getId());
            return mapper.selectList(query.last("LIMIT 100"));
        }, this::toDomain, visible);
    }

    @Override
    public boolean referencesSnapshot(String snapshotId) {
        return mapper.selectCount(new LambdaQueryWrapper<RunEntity>()
                .and(w -> w.eq(RunEntity::getSnapshotId, snapshotId)
                        .or().eq(RunEntity::getPreviousSnapshotId, snapshotId))) > 0;
    }

    @Override
    public boolean failRequested(long runId, String message) {
        return mapper.update(null, new LambdaUpdateWrapper<RunEntity>()
                .eq(RunEntity::getId, runId)
                .eq(RunEntity::getStatus, ExtractionStatus.REQUESTED.name())
                .set(RunEntity::getStatus, ExtractionStatus.FAILED.name())
                .set(RunEntity::getErrorMessage, message)
                .set(RunEntity::getFinishedAt, OffsetDateTime.now(ZoneOffset.UTC))) == 1;
    }

    @Override
    public boolean compareAndSetStatus(long runId, ExtractionStatus expected, ExtractionStatus next) {
        return mapper.update(null, new LambdaUpdateWrapper<RunEntity>()
                .eq(RunEntity::getId, runId)
                .eq(RunEntity::getStatus, expected.name())
                .set(RunEntity::getStatus, next.name())
                .set(RunEntity::getErrorMessage, null)
                .set(RunEntity::getFinishedAt, null)) == 1;
    }

    private RunEntity toEntity(ExtractionRun r) {
        RunEntity e = new RunEntity();
        e.setId(r.id());
        e.setDataSourceId(r.dataSourceId());
        e.setScopeKey(r.scopeKey());
        e.setExtractionType(r.extractionType().name());
        e.setTriggerType(r.triggerType().name());
        e.setSnapshotId(r.snapshotId());
        e.setPreviousSnapshotId(r.previousSnapshotId());
        e.setStartedAt(toOdt(r.startedAt()));
        e.setFinishedAt(toOdt(r.finishedAt()));
        e.setStatus(r.status().name());
        e.setRecordsCreated(r.recordsCreated());
        e.setRecordsUpdated(r.recordsUpdated());
        e.setRecordsDeleted(r.recordsDeleted());
        e.setErrorMessage(r.errorMessage());
        return e;
    }

    private ExtractionRun toDomain(RunEntity e) {
        ExtractionRun run =
                new ExtractionRun(
                        e.getDataSourceId(),
                        e.getScopeKey(),
                        ExtractionType.valueOf(e.getExtractionType()),
                        TriggerType.valueOf(e.getTriggerType()));
        run.restoreState(
                e.getId(),
                ExtractionStatus.valueOf(e.getStatus()),
                toInstant(e.getStartedAt()),
                toInstant(e.getFinishedAt()),
                e.getSnapshotId(),
                e.getPreviousSnapshotId(),
                e.getRecordsCreated() == null ? 0L : e.getRecordsCreated(),
                e.getRecordsUpdated() == null ? 0L : e.getRecordsUpdated(),
                e.getRecordsDeleted() == null ? 0L : e.getRecordsDeleted(),
                e.getErrorMessage());
        return run;
    }

    private static OffsetDateTime toOdt(Instant i) {
        return i == null ? null : i.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
