package com.eda.util;

import com.eda.domain.model.ExternalRelation;
import com.eda.domain.model.ExternalResource;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class ContentHasherTest {

    @Test
    void excludesTimestampsAndIgnoresAttributeAndRelationOrder() {
        Map<String, String> attrsA = new LinkedHashMap<>();
        attrsA.put("priority", "P1");
        attrsA.put("owner", "alice");

        Map<String, String> attrsB = new LinkedHashMap<>();
        attrsB.put("owner", "alice");
        attrsB.put("priority", "P1");

        ExternalRelation r1 = new ExternalRelation("OUT", "satisfies", "sys", "REQ-2", null);
        ExternalRelation r2 = new ExternalRelation("IN", "verifies", "qa", "TC-1", "1.0");

        ExternalResource a =
                new ExternalResource(
                        "sys", "REQ-1", "Requirement", "Title", "Body", null, false,
                        Instant.parse("2025-01-01T00:00:00Z"),
                        Instant.parse("2025-01-02T00:00:00Z"),
                        attrsA, List.of(r1, r2));
        ExternalResource b =
                new ExternalResource(
                        "sys", "REQ-1", "Requirement", "Title", "Body", null, false,
                        Instant.parse("2026-06-01T00:00:00Z"),
                        Instant.parse("2026-06-02T00:00:00Z"),
                        attrsB, List.of(r2, r1));

        assertEquals(ContentHasher.hash(a), ContentHasher.hash(b));
    }

    @Test
    void detectsContentAndDeletedFlagChanges() {
        ExternalResource base =
                new ExternalResource(
                        "sys", "REQ-1", "Requirement", "Title", "Body", null, false, null, null, Map.of(), List.of());
        ExternalResource modified =
                new ExternalResource(
                        "sys", "REQ-1", "Requirement", "Title", "Body v2", null, false, null, null, Map.of(), List.of());
        ExternalResource softDeleted =
                new ExternalResource(
                        "sys", "REQ-1", "Requirement", "Title", "Body", null, true, null, null, Map.of(), List.of());

        assertNotEquals(ContentHasher.hash(base), ContentHasher.hash(modified));
        assertNotEquals(ContentHasher.hash(base), ContentHasher.hash(softDeleted));
    }
}
