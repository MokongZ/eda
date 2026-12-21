package com.eda.web;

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

    public AcquisitionController(AcquisitionService acquisitionService) {
        this.acquisitionService = acquisitionService;
    }

    @PostMapping
    public AcquisitionRecord trigger(
            @RequestParam(required = false) String dataSourceId,
            @RequestParam(required = false) String scope) {
        return acquisitionService.acquire(TriggerType.MANUAL, dataSourceId, scope);
    }

    @GetMapping
    public List<AcquisitionRecord> recent(@RequestParam(defaultValue = "20") int limit) {
        return acquisitionService.recent(limit);
    }
}
