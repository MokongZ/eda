package com.eda.persistence;

import com.eda.domain.model.ExtractionRun;

import java.util.List;
import java.util.Optional;

public interface RunRepository {

    void insert(ExtractionRun run);

    void update(ExtractionRun run);

    Optional<ExtractionRun> findById(long id);

    default List<ExtractionRun> recent(int limit) { return recent(limit, value -> true); }

    List<ExtractionRun> recent(int limit, java.util.function.Predicate<ExtractionRun> visible);

    boolean referencesSnapshot(String snapshotId);

    /** Conditional failure of a still-queued request, never overwrite another worker's terminal result. */
    boolean failRequested(long runId, String message);

    boolean compareAndSetStatus(long runId, com.eda.domain.enums.ExtractionStatus expected,
                                com.eda.domain.enums.ExtractionStatus next);
}
