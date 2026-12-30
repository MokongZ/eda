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
    @Test
    void nullAndEmptyAreDistinctAndFrameBoundariesCannotCollide() {
        var a=new ExternalResource("c","id","R",null,"body",null,false,null,null,Map.of(),List.of());
        var b=new ExternalResource("c","id","R","","body",null,false,null,null,Map.of(),List.of());
        assertNotEquals(ContentHasher.hash(a),ContentHasher.hash(b));
        var c=new ExternalResource("c","id","R","x\u001Econtent=y","z",null,false,null,null,Map.of(),List.of());
        var d=new ExternalResource("c","id","R","x","y\u001Econtent=z",null,false,null,null,Map.of(),List.of());
        assertNotEquals(ContentHasher.hash(c),ContentHasher.hash(d));
    }
    @Test
    void rejectsUnpairedSurrogatesRatherThanHashingQuestionMark() {
        String unpaired=String.valueOf((char)0xD800);
        var resource=new ExternalResource("c","id","R",unpaired,"body",null,false,null,null,Map.of(),List.of());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->ContentHasher.hash(resource));
        var attrs=new ExternalResource("c","id","R","title","body",null,false,null,null,Map.of("x",unpaired),List.of());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->ContentHasher.hash(attrs));
    }
}
