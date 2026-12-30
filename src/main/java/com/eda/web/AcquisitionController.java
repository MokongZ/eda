package com.eda.web;

import com.eda.web.security.ApiAccess;
import com.eda.config.ApiSecurityProperties.Role;
import com.eda.config.ScheduleProperties;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.AcquisitionRecord;
import com.eda.service.AcquisitionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/acquisitions")
public class AcquisitionController {

    private final AcquisitionService acquisitionService;
    private final ScheduleProperties schedule;
    private final com.eda.service.ExtractionService extraction;

    public AcquisitionController(AcquisitionService acquisitionService,ScheduleProperties schedule,com.eda.service.ExtractionService extraction) {
        this.acquisitionService = acquisitionService;
        this.schedule=schedule;
        this.extraction=extraction;
    }

    @PostMapping
    public AcquisitionRecord trigger(
            @RequestParam(required = false) String dataSourceId,
            @RequestParam(required = false) String scope) {
        String source=dataSourceId==null||dataSourceId.isBlank()?schedule.dataSourceId():dataSourceId;
        String scopeKey=scope==null||scope.isBlank()?schedule.scope():scope;
        ApiAccess.require(Role.INGESTOR,source,scopeKey);
        return sanitize(acquisitionService.acquire(TriggerType.MANUAL,source,scopeKey));
    }

    @GetMapping
    public List<AcquisitionRecord> recent(@RequestParam(defaultValue = "20") int limit) {
        ApiAccess.role(Role.OBSERVER);
        return acquisitionService.recent(limit).stream().filter(record->ApiAccess.visible(record.dataSourceId(),record.scopeKey(),record.deliveryTargetId())
                && matchesOwner(record)).map(AcquisitionController::sanitize).toList();
    }
    private boolean matchesOwner(AcquisitionRecord record){
        if(record.runId()==null)return true;
        var run=extraction.getRun(record.runId());
        return run!=null&&run.dataSourceId().equals(record.dataSourceId())&&run.scopeKey().equals(record.scopeKey())
                &&extraction.targetOf(run.id()).filter(record.deliveryTargetId()::equals).isPresent();
    }
    private static AcquisitionRecord sanitize(AcquisitionRecord record){
        return new AcquisitionRecord(record.id(),record.dataSourceId(),record.scopeKey(),record.triggerType(),
                record.outcome(),record.runId(),record.outcome().name(),record.requestedAt(),record.deliveryTargetId());
    }
}
