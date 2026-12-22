package com.eda.store;

import com.eda.domain.model.ExternalResource;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Helper for connectors to write standard JSON snapshot bundles ({@code part_*.json} + {@code metadata.json}). */
public final class SnapshotRawWriter {

    private static final ObjectMapper MAPPER = LocalSnapshotStore.defaultMapper();

    private SnapshotRawWriter() {}

    public static void write(
            Path outputDir, String batchId, String scopeKey, List<ExternalResource> resources, int chunkSize) {
        try {
            Files.createDirectories(outputDir);
            int size = Math.max(1, chunkSize);
            int partCount = 0;
            for (int i = 0; i < resources.size(); i += size) {
                List<ExternalResource> slice = resources.subList(i, Math.min(i + size, resources.size()));
                MAPPER.writeValue(
                        outputDir.resolve(LocalSnapshotStore.PART_PREFIX + partCount + ".json").toFile(),
                        slice);
                partCount++;
            }
            Map<String, Object> md = new LinkedHashMap<>();
            md.put("batchId", batchId);
            md.put("scopeKey", scopeKey);
            md.put("kind", "FULL");
            md.put("complete", true);
            md.put("recordCount", resources.size());
            md.put("partCount", partCount);
            MAPPER.writeValue(outputDir.resolve(LocalSnapshotStore.METADATA).toFile(), md);
        } catch (IOException e) {
            throw new UncheckedIOException("failed writing snapshot bundle to " + outputDir, e);
        }
    }
}
