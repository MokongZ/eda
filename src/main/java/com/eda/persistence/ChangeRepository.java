package com.eda.persistence;

import com.eda.domain.model.ExternalChange;

import java.util.List;

public interface ChangeRepository {

    void saveAll(long runId, String sourceSystem, String sourceInstanceId, List<ExternalChange> changes);

    List<ExternalChange> findByRunId(long runId);
}
