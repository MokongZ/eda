package com.eda.connector.drop;

import com.eda.connector.DataSourceConnector;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.ExtractionRequest;
import com.eda.domain.model.ExtractionTask;
import com.eda.exception.EdaException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Built-in connector that ingests standard JSON snapshot bundles dropped into a local directory
 * (e.g. uploaded via {@code POST /api/drop} or pushed by an external agent/exporter).
 *
 * <p>Strictly matches {@code metadata.json#scopeKey} against the requested scope to prevent
 * ingesting a partial snapshot into a wider scope.
 */
public class LocalDropConnector implements DataSourceConnector {

    public static final String DEFAULT_DATA_SOURCE_ID = "local-drop";

    private final String dataSourceId;
    private final Path dropDir;
    private final ObjectMapper mapper = new ObjectMapper();

    public LocalDropConnector(String dataSourceId, Path dropDir) {
        this.dataSourceId = dataSourceId;
        this.dropDir = dropDir;
    }

    @Override
    public String dataSourceId() {
        return dataSourceId;
    }

    @Override
    public String sourceSystem() {
        return "drop";
    }

    @Override
    public AccessMode accessMode() {
        return AccessMode.DROP;
    }

    @Override
    public ExtractionTask startExtraction(ExtractionRequest request, long runId) {
        String requestedScope = request.scope().scopeKey();
        Path matched = findLatestMatching(requestedScope);
        return ExtractionTask.ready("drop-" + runId, dataSourceId, matched);
    }

    @Override
    public ExtractionTask getStatus(ExtractionTask task) {
        return task;
    }

    @Override
    public Path retrieve(ExtractionTask task) {
        return task.rawOutputDir();
    }

    @Override
    public void cancel(ExtractionTask task) {
        // nothing to cancel for local drop
    }

    private Path findLatestMatching(String requestedScope) {
        if (!Files.isDirectory(dropDir)) {
            throw new EdaException("drop directory does not exist: " + dropDir);
        }
        List<Path> candidates;
        try (Stream<Path> s = Files.list(dropDir)) {
            candidates =
                    s.filter(Files::isDirectory)
                            .filter(p -> p.getFileName().toString().startsWith("snapshot_"))
                            .filter(p -> Files.isRegularFile(p.resolve("metadata.json")))
                            .sorted(Comparator.comparing(LocalDropConnector::lastModifiedSafe).reversed())
                            .toList();
        } catch (IOException e) {
            throw new EdaException("cannot scan drop directory: " + dropDir, e);
        }

        for (Path dir : candidates) {
            String declared = readScopeKeyOf(dir, mapper);
            if (requestedScope.equals(declared)) {
                return dir;
            }
        }

        String available =
                candidates.stream()
                        .map(p -> p.getFileName() + "(scopeKey=" + readScopeKeyOf(p, mapper) + ")")
                        .toList()
                        .toString();
        throw new EdaException(
                "no dropped snapshot matches scopeKey='"
                        + requestedScope
                        + "' in "
                        + dropDir
                        + "; available="
                        + available);
    }

    public static String readScopeKeyOf(Path snapshotDir, ObjectMapper mapper) {
        Path md = snapshotDir.resolve("metadata.json");
        if (!Files.isRegularFile(md)) {
            return null;
        }
        try {
            JsonNode root = mapper.readTree(md.toFile());
            JsonNode scopeNode = root.get("scopeKey");
            if (scopeNode == null || scopeNode.isNull()) {
                scopeNode = root.get("scope");
            }
            if (scopeNode == null || scopeNode.isNull()) {
                return null;
            }
            String v = scopeNode.asText("").trim();
            return v.isEmpty() ? null : v;
        } catch (IOException e) {
            return null;
        }
    }

    private static long lastModifiedSafe(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }
}
