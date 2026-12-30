package com.eda.persistence.mybatis;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.eda.domain.model.SnapshotMeta;
import com.eda.persistence.SnapshotCatalogRepository;
import com.eda.persistence.entity.SnapshotEntity;
import com.eda.persistence.mapper.SnapshotMapper;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

@Repository
public class MybatisSnapshotCatalogRepository implements SnapshotCatalogRepository {

    private final SnapshotMapper mapper;

    public MybatisSnapshotCatalogRepository(SnapshotMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public boolean saveIfAbsent(SnapshotMeta meta) {
        if (mapper.selectById(meta.snapshotId()) != null) {
            return false;
        }
        SnapshotEntity e = new SnapshotEntity();
        e.setSnapshotId(meta.snapshotId());
        e.setRunId(meta.runId());
        e.setDataSourceId(meta.dataSourceId());
        e.setScopeKey(meta.scopeKey());
        e.setStatus(meta.status());
        e.setStorageLocation(meta.storageLocation());
        e.setChecksum(meta.checksum());
        e.setResourceCount(meta.resourceCount());
        e.setRelationCount(meta.relationCount());
        e.setSourceVersion(meta.sourceVersion());
        e.setCreatedAt(toOdt(meta.createdAt()));
        e.setCompletedAt(toOdt(meta.completedAt()));
        mapper.insert(e);
        return true;
    }

    @Override
    public Optional<SnapshotMeta> findById(String snapshotId) {
        return Optional.ofNullable(mapper.selectById(snapshotId)).map(this::toDomain);
    }

    @Override
    public List<SnapshotMeta> recent(int limit, java.util.function.Predicate<SnapshotMeta> visible) {
        return RecentPage.<SnapshotEntity, SnapshotMeta>collect(limit, cursor -> {
            var query = new LambdaQueryWrapper<SnapshotEntity>()
                    .orderByDesc(SnapshotEntity::getCreatedAt)
                    .orderByDesc(SnapshotEntity::getSnapshotId);
            if (cursor != null) {
                query.and(q -> q.lt(SnapshotEntity::getCreatedAt, cursor.getCreatedAt())
                        .or(same -> same.eq(SnapshotEntity::getCreatedAt, cursor.getCreatedAt())
                                .lt(SnapshotEntity::getSnapshotId, cursor.getSnapshotId())));
            }
            return mapper.selectList(query.last("LIMIT 100"));
        }, this::toDomain, visible);
    }

    @Override
    public void deleteById(String snapshotId) {
        mapper.deleteById(snapshotId);
    }

    private SnapshotMeta toDomain(SnapshotEntity e) {
        return new SnapshotMeta(
                e.getSnapshotId(),
                e.getRunId() == null ? 0L : e.getRunId(),
                e.getDataSourceId(),
                e.getScopeKey(),
                e.getStatus(),
                e.getStorageLocation(),
                e.getChecksum(),
                e.getResourceCount() == null ? 0L : e.getResourceCount(),
                e.getRelationCount() == null ? 0L : e.getRelationCount(),
                e.getSourceVersion(),
                toInstant(e.getCreatedAt()),
                toInstant(e.getCompletedAt()));
    }

    private static OffsetDateTime toOdt(Instant i) {
        return i == null ? null : i.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
