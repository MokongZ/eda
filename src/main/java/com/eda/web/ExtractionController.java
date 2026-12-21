package com.eda.web;

import com.eda.dto.req.RunRequest;
import com.eda.dto.resp.ChangeResp;
import com.eda.dto.resp.RunResponse;
import com.eda.service.ExtractionService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/extractions")
public class ExtractionController {

    private final ExtractionService service;

    public ExtractionController(ExtractionService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Long> submit(@RequestBody RunRequest req) {
        long runId = service.submit(req.toDomain());
        return Map.of("runId", runId);
    }

    @GetMapping("/{id}")
    public RunResponse get(@PathVariable long id) {
        var run = service.getRun(id);
        if (run == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "run not found: " + id);
        }
        return RunResponse.from(run);
    }

    @PostMapping("/{id}/replay")
    public RunResponse replay(@PathVariable long id) {
        return RunResponse.from(service.replay(id));
    }

    @GetMapping("/{id}/changes")
    public List<ChangeResp> changes(@PathVariable long id) {
        if (service.getRun(id) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "run not found: " + id);
        }
        return service.changesOf(id).stream().map(ChangeResp::from).toList();
    }

    @GetMapping
    public List<RunResponse> recent(@RequestParam(defaultValue = "20") int limit) {
        return RunResponse.from(service.recent(limit));
    }
}
