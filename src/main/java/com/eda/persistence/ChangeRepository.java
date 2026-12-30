package com.eda.persistence;

import com.eda.domain.model.ExternalChange;

import java.util.List;

public interface ChangeRepository {

    void saveAll(long runId, String sourceSystem, String sourceInstanceId, List<ExternalChange> changes);

    List<ExternalChange> findByRunId(long runId);

    void deleteByRunId(long runId);

    /** Ordered by phase then database row id; after cursor is exclusive. */
    record ChangeRow(long id,int phase,ExternalChange change) {}
    List<ChangeRow> pageByRunId(long runId,int afterPhase,long afterId,int limit);
}
