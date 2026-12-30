package com.eda.service;

import com.eda.config.ScheduleProperties;
import com.eda.domain.enums.AcquisitionOutcome;
import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.AcquisitionRecord;
import com.eda.domain.model.ExtractionRequest;
import com.eda.domain.model.ExtractionScope;
import com.eda.exception.EdaException;
import com.eda.persistence.AcquisitionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Unified acquisition trigger entry point shared by scheduled jobs and manual REST triggers.
 * Every attempt (DISPATCHED / SKIPPED / FAILED) is audited in {@code acquisition_request}.
 */
@Service
public class AcquisitionService {

    private static final Logger log = LoggerFactory.getLogger(AcquisitionService.class);

    private final ScheduleProperties schedule;
    private final AcquisitionRepository repository;
    private final ExtractionService extractionService;

    public AcquisitionService(
            ScheduleProperties schedule,
            AcquisitionRepository repository,
            ExtractionService extractionService) {
        this.schedule = schedule;
        this.repository = repository;
        this.extractionService = extractionService;
    }

    public AcquisitionRecord acquire(TriggerType triggerType) {
        return acquire(triggerType, schedule.dataSourceId(), schedule.scope());
    }

    public AcquisitionRecord acquire(TriggerType triggerType, String dataSourceId, String scopeKey) {
        String ds = (dataSourceId == null || dataSourceId.isBlank()) ? schedule.dataSourceId() : dataSourceId;
        String scope = (scopeKey == null || scopeKey.isBlank()) ? schedule.scope() : scopeKey;

        AcquisitionOutcome outcome;
        Long runId = null;
        String message;
        try {
            Optional<Long> submitted =
                    extractionService.submitIfIdle(
                            new ExtractionRequest(
                                    ds,
                                    new ExtractionScope(scope),
                                    ExtractionType.INCREMENTAL,
                                    triggerType));
            if (submitted.isPresent()) {
                runId = submitted.get();
                outcome = AcquisitionOutcome.DISPATCHED;
                message = "extraction submitted, runId=" + runId;
            } else {
                outcome = AcquisitionOutcome.SKIPPED;
                message = "another run for scope " + scope + " is in progress";
            }
        } catch (EdaException e) {
            outcome = AcquisitionOutcome.FAILED;
            message = "ACQUISITION_FAILED";
            log.warn("acquisition failed; error type {}",e.getClass().getSimpleName());
        }

        AcquisitionRecord record =
                new AcquisitionRecord(null, ds, scope, triggerType, outcome, runId, message, Instant.now(),"offline-fixture-v1");
        return repository.save(record);
    }

    public List<AcquisitionRecord> recent(int limit, java.util.function.Predicate<AcquisitionRecord> visible) {
        return repository.recent(limit, visible);
    }

    public List<AcquisitionRecord> recent(int limit) {
        return repository.recent(limit);
    }
}
