package com.eda.persistence.mybatis;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.eda.domain.enums.AcquisitionOutcome;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.AcquisitionRecord;
import com.eda.persistence.AcquisitionRepository;
import com.eda.persistence.entity.AcquisitionEntity;
import com.eda.persistence.mapper.AcquisitionMapper;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

@Repository
public class MybatisAcquisitionRepository implements AcquisitionRepository {

    private final AcquisitionMapper mapper;

    public MybatisAcquisitionRepository(AcquisitionMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public AcquisitionRecord save(AcquisitionRecord record) {
        AcquisitionEntity e = new AcquisitionEntity();
        e.setDataSourceId(record.dataSourceId());
        e.setScopeKey(record.scopeKey());
        e.setTriggerType(record.triggerType().name());
        e.setOutcome(record.outcome().name());
        e.setRunId(record.runId());
        e.setMessage(record.message());
        e.setDeliveryTargetId(record.deliveryTargetId());
        Instant ts = record.requestedAt() == null ? Instant.now() : record.requestedAt();
        e.setRequestedAt(ts.atOffset(ZoneOffset.UTC));
        mapper.insert(e);
        return toDomain(e);
    }

    @Override
    public List<AcquisitionRecord> recent(int limit, java.util.function.Predicate<AcquisitionRecord> visible) {
        return RecentPage.<AcquisitionEntity, AcquisitionRecord>collect(limit, cursor -> {
            var query = new LambdaQueryWrapper<AcquisitionEntity>()
                    .orderByDesc(AcquisitionEntity::getId);
            if (cursor != null) query.lt(AcquisitionEntity::getId, cursor.getId());
            return mapper.selectList(query.last("LIMIT 100"));
        }, this::toDomain, visible);
    }

    private AcquisitionRecord toDomain(AcquisitionEntity e) {
        return new AcquisitionRecord(
                e.getId(),
                e.getDataSourceId(),
                e.getScopeKey(),
                TriggerType.valueOf(e.getTriggerType()),
                AcquisitionOutcome.valueOf(e.getOutcome()),
                e.getRunId(),
                e.getMessage(),
                e.getRequestedAt() == null ? null : e.getRequestedAt().toInstant(),e.getDeliveryTargetId());
    }
}
