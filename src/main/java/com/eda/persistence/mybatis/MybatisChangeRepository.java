package com.eda.persistence.mybatis;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.eda.domain.enums.ChangeSubjectType;
import com.eda.domain.enums.ChangeType;
import com.eda.domain.model.ExternalChange;
import com.eda.persistence.ChangeRepository;
import com.eda.persistence.entity.ChangeEntity;
import com.eda.persistence.mapper.ChangeMapper;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class MybatisChangeRepository implements ChangeRepository {

    private final ChangeMapper mapper;

    public MybatisChangeRepository(ChangeMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void saveAll(
            long runId, String sourceSystem, String sourceInstanceId, List<ExternalChange> changes) {
        if (changes == null || changes.isEmpty()) {
            return;
        }
        for (ExternalChange c : changes) {
            ChangeEntity e = new ChangeEntity();
            e.setRunId(runId);
            e.setDeliveryPhase(phase(c));
            e.setSubjectType(c.subjectType().name());
            e.setChangeType(c.changeType().name());
            e.setSourceSystem(sourceSystem);
            e.setSourceInstanceId(sourceInstanceId);
            e.setResourceType(c.resourceType());
            e.setContainerKey(c.containerKey());
            e.setExternalId(c.externalId());
            e.setTargetResourceType(c.targetResourceType());
            e.setTargetExternalId(c.targetExternalId());
            e.setRelationType(c.relationType());
            e.setTargetContainerKey(c.targetContainerKey());
            e.setRelationDirection(c.relationDirection());
            e.setRelationId(c.relationId());
            e.setTargetVersion(c.targetVersion());
            e.setTargetVisibility(c.targetVisibility());
            e.setBeforeHash(c.beforeHash());
            e.setAfterHash(c.afterHash());
            e.setPayloadRef(c.payloadRef());
            mapper.insert(e);
        }
    }

    @Override
    public void deleteByRunId(long runId) {
        mapper.delete(new LambdaQueryWrapper<ChangeEntity>().eq(ChangeEntity::getRunId, runId));
    }

    @Override
    public List<ExternalChange> findByRunId(long runId) {
        return mapper.selectList(
                        new LambdaQueryWrapper<ChangeEntity>()
                                .eq(ChangeEntity::getRunId, runId)
                                .orderByAsc(ChangeEntity::getDeliveryPhase,ChangeEntity::getId))
                .stream().map(MybatisChangeRepository::toDomain).toList();
    }

    @Override
    public List<ChangeRow> pageByRunId(long runId,int afterPhase,long afterId,int limit) {
        int size=Math.max(1,Math.min(limit,500));
        return mapper.selectList(new LambdaQueryWrapper<ChangeEntity>()
                .eq(ChangeEntity::getRunId,runId)
                .and(w->w.gt(ChangeEntity::getDeliveryPhase,afterPhase)
                        .or(n->n.eq(ChangeEntity::getDeliveryPhase,afterPhase).gt(ChangeEntity::getId,afterId)))
                .orderByAsc(ChangeEntity::getDeliveryPhase,ChangeEntity::getId)
                .last("LIMIT "+size)).stream().map(e->new ChangeRow(e.getId(),e.getDeliveryPhase(),toDomain(e))).toList();
    }

    private static int phase(ExternalChange c) {
        if(c.subjectType()==ChangeSubjectType.RESOURCE)
            return c.changeType()==ChangeType.DELETE?3:0;
        return c.changeType()==ChangeType.DELETE?1:2;
    }

    private static ExternalChange toDomain(ChangeEntity e) {
        return new ExternalChange(ChangeSubjectType.valueOf(e.getSubjectType()),ChangeType.valueOf(e.getChangeType()),
                e.getResourceType(),e.getContainerKey(),e.getExternalId(),e.getTargetResourceType(),
                e.getTargetExternalId(),e.getRelationType(),e.getBeforeHash(),e.getAfterHash(),
                e.getPayloadRef(),e.getTargetContainerKey(),e.getRelationDirection(),e.getRelationId(),
                e.getTargetVersion(),e.getTargetVisibility());
    }
}
