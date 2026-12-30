package com.eda.service;

import com.eda.config.DropProperties;
import com.eda.connector.drop.LocalDropConnector;
import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.ExtractionRequest;
import com.eda.domain.model.ExtractionScope;
import com.eda.exception.EdaException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Automatically triggers extraction after a snapshot bundle is uploaded to {@code POST /api/drop}. */
@Service
public class DropAutoExtractService {

    private static final Logger log = LoggerFactory.getLogger(DropAutoExtractService.class);

    private final DropProperties props;
    private final ExtractionService extractionService;
    private final ObjectMapper json = new ObjectMapper();

    public DropAutoExtractService(DropProperties props, ExtractionService extractionService) {
        this.props = props;
        this.extractionService = extractionService;
    }

    public Map<String, Object> triggerFor(Path dropDir, List<String> entries) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!Boolean.TRUE.equals(props.autoExtract())) {
            out.put("skipped", "auto-extract disabled (eda.drop.auto-extract=false)");
            return out;
        }
        List<String> snapshotDirs = topLevelSnapshotDirs(entries);
        if (snapshotDirs.isEmpty()) {
            out.put("skipped", "no snapshot_* directory in uploaded zip");
            return out;
        }
        List<Map<String, Object>> results = new ArrayList<>();
        for (String name : snapshotDirs) {
            results.add(triggerOne(dropDir.resolve(name)));
        }
        out.put("results", results);
        return out;
    }

    /** Trigger precisely the published upload, never reselect a newer matching scope. */
    public Map<String, Object> triggerForBatch(Path dropDir, String bundleRef) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!Boolean.TRUE.equals(props.autoExtract())) {
            out.put("skipped", "auto-extract disabled");
            return out;
        }
        out.put("results", List.of(triggerOne(dropDir.resolve(bundleRef), bundleRef)));
        return out;
    }

    private Map<String, Object> triggerOne(Path snapshotDir) {
        return triggerOne(snapshotDir, null);
    }

    private Map<String, Object> triggerOne(Path snapshotDir, String bundleRef) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("snapshotDir", snapshotDir.getFileName().toString());
        if (!Files.isDirectory(snapshotDir)) {
            r.put("skipped", "directory not found on disk");
            return r;
        }
        String scopeKey = LocalDropConnector.readScopeKeyOf(snapshotDir, json);
        if (scopeKey == null || scopeKey.isBlank()) {
            r.put("skipped", "metadata.json declares no scopeKey; refusing to guess scope");
            return r;
        }
        r.put("scopeKey", scopeKey);

        ExtractionRequest request =
                new ExtractionRequest(
                        props.dataSourceId(),
                        new ExtractionScope(scopeKey),
                        ExtractionType.INCREMENTAL,
                        TriggerType.DROP, bundleRef);
        try {
            if(bundleRef!=null) {
                long runId=extractionService.submit(request);
                r.put("runId",runId);
                r.put("status","QUEUED");
                log.info("[drop] durable upload queued: scope={} run={}",scopeKey,runId);
            } else {
                Optional<Long> runId=extractionService.submitIfIdle(request);
                if(runId.isPresent())r.put("runId",runId.get());
                else r.put("skipped","another run for scope "+scopeKey+" is in progress");
            }
        } catch (EdaException e) {
            r.put("error", e.getMessage());
        }
        return r;
    }

    private static List<String> topLevelSnapshotDirs(List<String> entries) {
        List<String> dirs = new ArrayList<>();
        for (String e : entries) {
            int slash = e.indexOf('/');
            if (slash <= 0) {
                continue;
            }
            String top = e.substring(0, slash);
            if (top.startsWith("snapshot_") && !dirs.contains(top)) {
                dirs.add(top);
            }
        }
        return dirs;
    }
}
