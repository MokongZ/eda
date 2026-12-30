package com.eda.diff;

import com.eda.domain.enums.ChangeType;
import com.eda.domain.model.ExternalChange;
import com.eda.domain.model.ExternalResource;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SnapshotDiffDetectorTest {

    private final SnapshotDiffDetector detector = new SnapshotDiffDetector();

    private static ExternalResource res(String container, String id, String content) {
        return new ExternalResource(
                container, id, "Requirement", id, content, null, false, null, null, Map.of(), List.of());
    }

    @Test
    void sameExternalIdOfDifferentTypesIsDistinct() {
        var requirement = res("c", "id", "body");
        var module = new ExternalResource("c", "id", "Module", "id", "body", null, false,
                null, null, Map.of(), List.of());
        List<ExternalResource> prev = new ArrayList<>(List.of(requirement, module));
        prev.sort(SnapshotDiffDetector.IDENTITY_ORDER);
        var changes = new ArrayList<ExternalChange>();
        var stats = detector.detect(prev.iterator(), List.of(requirement).iterator(), changes::add);
        assertEquals(1, stats.deleted());
        assertEquals(0, stats.created());
        assertEquals(0, stats.updated());
        assertEquals("Module", changes.get(0).resourceType());
    }

    @Test
    void detectsCreateUpdateDeleteAcrossContainersWithoutCollision() {
        List<ExternalResource> prev = new ArrayList<>(List.of(
                res("proj-a", "1", "unchanged"),
                res("proj-a", "2", "old-body"),
                res("proj-b", "1", "to-be-deleted")));
        List<ExternalResource> curr = new ArrayList<>(List.of(
                res("proj-a", "1", "unchanged"),
                res("proj-a", "2", "new-body"),
                res("proj-b", "2", "created-in-b")));

        prev.sort(SnapshotDiffDetector.IDENTITY_ORDER);
        curr.sort(SnapshotDiffDetector.IDENTITY_ORDER);

        List<ExternalChange> changes = new ArrayList<>();
        ChangeDetector.Stats stats = detector.detect(prev.iterator(), curr.iterator(), changes::add);

        assertEquals(1, stats.created());
        assertEquals(1, stats.updated());
        assertEquals(1, stats.deleted());
        assertEquals(3, changes.size());
        assertEquals(ChangeType.UPDATE, changes.get(0).changeType());
        assertEquals("proj-a", changes.get(0).containerKey());
        assertEquals("2", changes.get(0).externalId());
        assertEquals(ChangeType.DELETE, changes.get(1).changeType());
        assertEquals("proj-b", changes.get(1).containerKey());
        assertEquals("1", changes.get(1).externalId());
        assertEquals(ChangeType.CREATE, changes.get(2).changeType());
        assertEquals("proj-b", changes.get(2).containerKey());
        assertEquals("2", changes.get(2).externalId());
    }
}
