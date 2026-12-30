package com.eda.persistence;

import com.eda.domain.model.AcquisitionRecord;

import java.util.List;

public interface AcquisitionRepository {

    AcquisitionRecord save(AcquisitionRecord record);

    default List<AcquisitionRecord> recent(int limit) { return recent(limit, value -> true); }

    List<AcquisitionRecord> recent(int limit, java.util.function.Predicate<AcquisitionRecord> visible);
}
