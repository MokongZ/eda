package com.eda.store;

import com.eda.domain.model.ExternalResource;
import com.eda.domain.model.SnapshotMeta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalSnapshotStoreTest {

    @TempDir
    Path tempDir;

    private static ExternalResource res(String container, String id, String text) {
        return new ExternalResource(
                container, id, "Requirement", id, text, null, false, null, null, Map.of(), List.of());
    }

    @Test
    void contentAddressedIdempotencyAndDerivation() {
        LocalSnapshotStore store = new LocalSnapshotStore(tempDir.resolve("store"));
        Path raw1 = tempDir.resolve("raw1");
        SnapshotRawWriter.write(raw1, "batch-1", "SCOPE-A", List.of(res("c2", "2", "b"), res("c1", "1", "a")), 1);

        SnapshotMeta m1 = store.ingest(raw1, 1L, "ds", "SCOPE-A");
        SnapshotMeta m1Again = store.ingest(raw1, 2L, "ds", "SCOPE-A");
        assertEquals("batch-1", m1.snapshotId());
        assertEquals(m1.snapshotId(), m1Again.snapshotId());

        // Different content with same batchId gets derived id
        Path raw2 = tempDir.resolve("raw2");
        SnapshotRawWriter.write(raw2, "batch-1", "SCOPE-A", List.of(res("c1", "1", "changed")), 10);
        SnapshotMeta m2 = store.ingest(raw2, 3L, "ds", "SCOPE-A");
        assertNotEquals("batch-1", m2.snapshotId());
        assertTrue(m2.snapshotId().startsWith("batch-1-"));

        // Deterministic ordering
        List<ExternalResource> loaded = new ArrayList<>();
        store.resources(m1.snapshotId()).forEachRemaining(loaded::add);
        assertEquals(2, loaded.size());
        assertEquals("c1", loaded.get(0).containerKey());
        assertEquals("c2", loaded.get(1).containerKey());

        store.delete(m2.snapshotId());
        assertFalse(store.exists(m2.snapshotId()));
    }

    @Test
    void rejectsRecordCountMismatch() throws Exception {
        LocalSnapshotStore store = new LocalSnapshotStore(tempDir.resolve("store"));
        Path raw = tempDir.resolve("bad");
        SnapshotRawWriter.write(raw, "bad-batch", "SCOPE-A", List.of(res("c1", "1", "a")), 10);
        Files.writeString(
                raw.resolve("metadata.json"),
                "{\"batchId\":\"bad-batch\",\"scopeKey\":\"SCOPE-A\",\"recordCount\":99,\"partCount\":1}");

        assertThrows(SnapshotInvalidException.class, () -> store.ingest(raw, 1L, "ds", "SCOPE-A"));
    }

    @Test
    void rejectsEmptyPartialAndNonSnapshotInputs() throws Exception {
        var store = new LocalSnapshotStore(tempDir.resolve("store"));
        Path raw = tempDir.resolve("raw");
        SnapshotRawWriter.write(raw, "empty", "A", List.of(), 1);
        assertThrows(SnapshotInvalidException.class, () -> store.ingest(raw, 1, "ds", "A"));
        SnapshotRawWriter.write(raw, "input", "A", List.of(res("c", "1", "a")), 1);
        assertThrows(SnapshotInvalidException.class, () -> store.ingest(raw, 1, "ds", "B"));
        var mapper = LocalSnapshotStore.defaultMapper();
        var file = raw.resolve("metadata.json").toFile();
        var meta = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(file);
        for (String kind : List.of("DELTA", "EVENT", "unknown")) {
            mapper.writeValue(file, meta.put("kind", kind));
            assertThrows(SnapshotInvalidException.class, () -> store.ingest(raw, 1, "ds", "A"));
        }
        mapper.writeValue(file, meta.put("kind", "FULL").put("complete", false));
        assertThrows(SnapshotInvalidException.class, () -> store.ingest(raw, 1, "ds", "A"));
        mapper.writeValue(file, meta.put("complete", true));
        Files.writeString(raw.resolve("part_1.json"), "[]");
        assertThrows(SnapshotInvalidException.class, () -> store.ingest(raw, 1, "ds", "A"));
    }

    @Test
    void legacyInputCannotAuthorizeInferredDeletes() throws Exception {
        var store = new LocalSnapshotStore(tempDir.resolve("store"));
        Path raw = tempDir.resolve("legacy");
        SnapshotRawWriter.write(raw, "old", "A", List.of(res("c", "1", "a")), 1);
        Files.writeString(raw.resolve("metadata.json"), """
                {"batchId":"old","scopeKey":"A","recordCount":1,"partCount":1}
                """);
        store.ingest(raw, 1, "ds", "A");
        assertTrue(store.resources("old").hasNext());
        assertThrows(SnapshotInvalidException.class, () -> store.validateDeletions("old", "old", 1, 1));
    }
}
