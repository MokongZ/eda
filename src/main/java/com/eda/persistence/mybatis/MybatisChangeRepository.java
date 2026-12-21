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
            e.setBeforeHash(c.beforeHash());
            e.setAfterHash(c.afterHash());
            e.setPayloadRef(c.payloadRef());
            mapper.insert(e);
        }
    }

    @Override
    public List<ExternalChange> findByRunId(long runId) {
        return mapper.selectList(
                        new LambdaQueryWrapper<ChangeEntity>()
                                .eq(ChangeEntity::getRunId, runId)
                                .orderByAsc(ChangeEntity::getId))
                .stream()
                .map(
                        e ->
                                new ExternalChange(
                                        ChangeSubjectType.valueOf(e.getSubjectType()),
                                        ChangeType.valueOf(e.getChangeType()),
                                        e.getResourceType(),
                                        e.getContainerKey(),
                                        e.getExternalId(),
                                        e.getTargetResourceType(),
                                        e.getTargetExternalId(),
                                        e.getRelationType(),
                                        e.getBeforeHash(),
                                        e.getAfterHash(),
                                        e.getPayloadRef()))
                .toList();
    }
}
