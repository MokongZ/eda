package com.eda.persistence;

import com.eda.domain.model.ExtractionRun;

import java.util.List;
import java.util.Optional;

public interface RunRepository {

    void insert(ExtractionRun run);

    void update(ExtractionRun run);

    Optional<ExtractionRun> findById(long id);

    List<ExtractionRun> recent(int limit);
}
