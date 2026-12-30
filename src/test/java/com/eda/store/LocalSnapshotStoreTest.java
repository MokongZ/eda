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
        assertTrue(m1.snapshotId().matches("snap-[0-9a-f]{64}"));
        assertEquals(m1.snapshotId(), m1Again.snapshotId());

        // Different content with same batchId gets derived id
        Path raw2 = tempDir.resolve("raw2");
        SnapshotRawWriter.write(raw2, "batch-1", "SCOPE-A", List.of(res("c1", "1", "changed")), 10);
        SnapshotMeta m2 = store.ingest(raw2, 3L, "ds", "SCOPE-A");
        assertNotEquals(m1.snapshotId(), m2.snapshotId());
        assertTrue(m2.snapshotId().matches("snap-[0-9a-f]{64}"));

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
    void isolatesSourcesAndNeverRewritesPublishedBytes() throws Exception {
        LocalSnapshotStore store = new LocalSnapshotStore(tempDir.resolve("store"));
        Path raw = tempDir.resolve("raw");
        SnapshotRawWriter.write(raw, "shared-batch", "A", List.of(res("c", "1", "body")), 1);
        SnapshotMeta a = store.ingest(raw, 1L, "source-a", "A");
        Path part = store.location(a.snapshotId()).resolve("part_0.json");
        Files.setLastModifiedTime(part, java.nio.file.attribute.FileTime.fromMillis(123456789));
        var timeBefore = Files.getLastModifiedTime(part);
        byte[] bytesBefore = Files.readAllBytes(part);
        SnapshotMeta a2 = store.ingest(raw, 2L, "source-a", "A");
        SnapshotMeta b = store.ingest(raw, 3L, "source-b", "A");
        assertEquals(a.snapshotId(), a2.snapshotId());
        assertEquals(timeBefore, Files.getLastModifiedTime(part));
        org.junit.jupiter.api.Assertions.assertArrayEquals(bytesBefore, Files.readAllBytes(part));
        assertNotEquals(a.snapshotId(), b.snapshotId());
    }

    @Test
    void rejectsWrongScopeAndUnexpectedEntries() throws Exception {
        LocalSnapshotStore store = new LocalSnapshotStore(tempDir.resolve("store"));
        Path raw = tempDir.resolve("raw");
        SnapshotRawWriter.write(raw, "../untrusted-batch", "A", List.of(res("c", "1", "body")), 1);
        assertThrows(SnapshotInvalidException.class, () -> store.ingest(raw, 1L, "ds", "B"));
        Files.writeString(raw.resolve("unexpected.json"), "{}");
        assertThrows(SnapshotInvalidException.class, () -> store.ingest(raw, 2L, "ds", "A"));
        try (var children = Files.list(tempDir.resolve("store"))) {
            assertFalse(children.anyMatch(p -> p.getFileName().toString().startsWith("snap-")
                    || p.getFileName().toString().startsWith(".stage-")));
        }
        assertThrows(SnapshotInvalidException.class, () -> store.location("../outside"));
    }

    @Test
    void duplicateIdentityAcrossPartsIsRejected() {
        LocalSnapshotStore store = new LocalSnapshotStore(tempDir.resolve("store"));
        Path raw = tempDir.resolve("raw");
        SnapshotRawWriter.write(raw, "batch", "A",
                List.of(res("c", "1", "first"), res("c", "1", "second")), 1);
        assertThrows(SnapshotInvalidException.class, () -> store.ingest(raw, 1L, "ds", "A"));
    }

    @Test
    void requiresExplicitIntegralCountsAndRejectsAmbiguousJson() throws Exception {
        var store = new LocalSnapshotStore(tempDir.resolve("store"));
        Path raw = tempDir.resolve("empty");
        SnapshotRawWriter.write(raw, "empty", "A", List.of(), 10);
        var valid = store.ingest(raw, 1, "ds", "A");
        assertEquals(0, valid.resourceCount());
        assertTrue(store.exists(valid.snapshotId()));
        for (String invalid : List.of(
                "{\"batchId\":\"x\",\"scopeKey\":\"A\",\"partCount\":0}",
                "{\"batchId\":\"x\",\"scopeKey\":\"A\",\"partCount\":null,\"recordCount\":0}",
                "{\"batchId\":\"x\",\"scopeKey\":\"A\",\"partCount\":0.0,\"recordCount\":0}",
                "{\"batchId\":\"x\",\"scopeKey\":\"A\",\"partCount\":0,\"recordCount\":\"0\"}",
                "{\"batchId\":\"x\",\"scopeKey\":\"A\",\"partCount\":0,\"recordCount\":0,\"recordCount\":0}",
                "{\"batchId\":\"x\",\"scopeKey\":\"A\",\"partCount\":0,\"recordCount\":0} {}")) {
            Files.writeString(raw.resolve("metadata.json"), invalid);
            assertThrows(SnapshotInvalidException.class, () -> store.ingest(raw, 2, "ds", "A"));
        }
    }

    @Test
    void committedSnapshotCorruptionFailsClosed() throws Exception {
        var store = new LocalSnapshotStore(tempDir.resolve("store"));
        Path raw = tempDir.resolve("raw");
        SnapshotRawWriter.write(raw, "batch", "A", List.of(res("c", "1", "body")), 1);
        var meta = store.ingest(raw, 1, "ds", "A");
        Path part = store.location(meta.snapshotId()).resolve("part_0.json");
        String original = Files.readString(part);
        Files.writeString(part, original.replace("body", "bOdy"));
        assertThrows(SnapshotInvalidException.class, () -> store.resources(meta.snapshotId()));
        assertThrows(SnapshotInvalidException.class, () -> store.exists(meta.snapshotId()));
        Files.writeString(part, original);
        assertTrue(store.exists(meta.snapshotId()));
        Path marker = store.location(meta.snapshotId()).resolve(".content-fingerprint");
        String originalMarker = Files.readString(marker);
        Files.writeString(marker, "invalid");
        assertThrows(SnapshotInvalidException.class, () -> store.exists(meta.snapshotId()));
        Files.writeString(marker, originalMarker);
        Files.delete(part);
        assertThrows(SnapshotInvalidException.class, () -> store.exists(meta.snapshotId()));
    }

    @Test
    void legacySnapshotIsExplicitlyRejectedWithoutRebaseline() throws Exception {
        var store = new LocalSnapshotStore(tempDir.resolve("store"));
        Path legacy = store.location("历史 快照");
        Files.createDirectories(legacy);
        var e = assertThrows(SnapshotInvalidException.class, () -> store.exists("历史 快照"));
        assertTrue(e.getMessage().contains("migration"));
        assertThrows(SnapshotInvalidException.class, () -> store.location("../outside"));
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
}
