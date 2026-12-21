package com.eda.schedule;

import com.eda.domain.enums.TriggerType;
import com.eda.service.AcquisitionService;
import org.springframework.stereotype.Component;

@Component
public class ScheduledAcquisitionJob {

    private final AcquisitionService acquisitionService;

    public ScheduledAcquisitionJob(AcquisitionService acquisitionService) {
        this.acquisitionService = acquisitionService;
    }

    public void runOnce() {
        acquisitionService.acquire(TriggerType.SCHEDULED);
    }
}
