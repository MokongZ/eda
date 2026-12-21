package com.eda.persistence;

import com.eda.domain.model.AcquisitionRecord;

import java.util.List;

public interface AcquisitionRepository {

    AcquisitionRecord save(AcquisitionRecord record);

    List<AcquisitionRecord> recent(int limit);
}
