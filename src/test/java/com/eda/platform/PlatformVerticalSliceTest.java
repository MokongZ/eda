package com.eda.platform;

import com.eda.platform.PlatformModels.CandidateGroup;
import com.eda.platform.PlatformModels.Decision;
import com.eda.platform.PlatformModels.DecisionReq;
import com.eda.platform.PlatformModels.PullResult;
import com.eda.platform.PlatformModels.PushResult;
import com.eda.platform.PlatformModels.RelationView;
import com.eda.platform.PlatformModels.TraceView;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end tests for M1-Lite vertical slice covering scenarios 1-4, B, J, and traceability. */
@SpringBootTest
@ActiveProfiles("test")
class PlatformVerticalSliceTest {

    private static HttpServer simServer;
    private static String simBaseUrl;

    @Autowired private PlatformService service;

    @BeforeAll
    static void startSimServer() throws IOException {
        simServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        simServer.createContext(
                "/v1",
                ex -> {
                    String q = ex.getRequestURI().getQuery();
                    String body =
                            "page=1".equals(q)
                                    ? "{\"version\":\"v1\",\"count\":2,\"items\":[{\"id\":\"1\",\"project\":\"A\",\"code\":\"R1\",\"title\":\"Brake\"}],\"next\":2}"
                                    : "{\"version\":\"v1\",\"count\":2,\"items\":[{\"id\":\"1\",\"project\":\"B\",\"code\":\"R1\",\"title\":\"Brake B\"}],\"next\":null}";
                    sendJson(ex, 200, body);
                });
        simServer.createContext(
                "/v2",
                ex -> {
                    String q = ex.getRequestURI().getQuery();
                    String body =
                            switch (q == null ? "" : q) {
                                case "page=1" -> "{\"version\":\"v2\",\"count\":4,\"items\":[{\"id\":\"1\",\"project\":\"A\",\"code\":\"R1\",\"title\":\"Brake\"}],\"next\":2}";
                                case "page=2" -> "{\"version\":\"v2\",\"count\":4,\"items\":[{\"id\":\"1\",\"project\":\"B\",\"code\":\"R1\",\"title\":\"Brake B\"}],\"next\":3}";
                                case "page=3" -> "{\"version\":\"v2\",\"count\":4,\"items\":[{\"id\":\"2\",\"project\":\"A\",\"code\":\"R2\",\"title\":\"Stop\"}],\"next\":4}";
                                default -> "{\"version\":\"v2\",\"count\":4,\"items\":[{\"id\":\"3\",\"project\":\"A\",\"code\":\"R2\",\"title\":\"Stop candidate\"}],\"next\":null}";
                            };
                    sendJson(ex, 200, body);
                });
        simServer.createContext(
                "/interrupted",
                ex -> {
                    String q = ex.getRequestURI().getQuery();
                    if ("page=1".equals(q)) {
                        sendJson(
                                ex,
                                200,
                                "{\"version\":\"v2\",\"count\":2,\"items\":[{\"id\":\"1\",\"project\":\"A\",\"code\":\"R1\",\"title\":\"Brake\"}],\"next\":2}");
                    } else {
                        sendJson(ex, 503, "{\"error\":\"page interrupted\"}");
                    }
                });
        simServer.createContext(
                "/quality",
                ex -> sendJson(ex, 200, buildQualityArray(true)));
        simServer.createContext(
                "/quality/clean",
                ex -> sendJson(ex, 200, buildQualityArray(false)));
        simServer.start();
        simBaseUrl = "http://127.0.0.1:" + simServer.getAddress().getPort();
    }

    @AfterAll
    static void stopSimServer() {
        if (simServer != null) {
            simServer.stop(0);
        }
    }

    private static String buildQualityArray(boolean broken) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 1; i <= 100; i++) {
            if (i > 1) {
                sb.append(',');
            }
            String title = broken && (i == 7 || i == 42) ? "123" : ("\"Item " + i + "\"");
            sb.append("{\"project\":\"Q\",\"id\":\"")
                    .append(i)
                    .append("\",\"code\":\"R")
                    .append(i)
                    .append("\",\"title\":")
                    .append(title)
                    .append('}');
        }
        sb.append(']');
        return sb.toString();
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange ex, int status, String json)
            throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static JsonNode json(String s) throws Exception {
        return CanonicalJson.mapper().readTree(s);
    }

    @Test
    void scenarios1to4_and_interruptedWindow_and_traceability() throws Exception {
        String reqKey = "req-" + UUID.randomUUID().toString().substring(0, 6);
        String taskKey = "tasks-" + UUID.randomUUID().toString().substring(0, 6);
        service.createInstance(new PlatformModels.CreateInstanceReq(reqKey, "A", "REST_PULL", simBaseUrl, "main", "Requirement"));
        service.createInstance(new PlatformModels.CreateInstanceReq(taskKey, "A", "HTTP_PUSH", simBaseUrl, "main", "Task"));

        // Scenario 1: Push e1 twice -> first APPLIED (trimmed R1, open->PENDING), second DUPLICATE
        JsonNode e1 = json("{\"eventId\":\"e1\",\"revision\":1,\"task\":{\"id\":\"T1\",\"project\":\"A\",\"reqRef\":\" R1 \",\"state\":\"open\"}}");
        PushResult p1 = service.pushEvents("A", taskKey, List.of(e1, e1));
        assertEquals("APPLIED", p1.events().get(0).outcome());
        assertEquals("DUPLICATE", p1.events().get(1).outcome());
        long taskId = p1.events().get(0).entityId();

        // Scenario 1 check: waiting for requirement, no link yet
        CandidateGroup afterE1 =
                service.listLinkStates("A").stream().filter(g -> g.toEntityId().equals(taskId)).findFirst().orElseThrow();
        assertEquals("UNMATCHED", afterE1.linkState());
        assertEquals("PENDING", afterE1.toStatus());

        // Same eventId with different payload -> CONFLICT
        JsonNode e1Diff = json("{\"eventId\":\"e1\",\"revision\":1,\"task\":{\"id\":\"T1\",\"project\":\"A\",\"reqRef\":\"R9\",\"state\":\"open\"}}");
        assertEquals("CONFLICT", service.pushEvents("A", taskKey, List.of(e1Diff)).events().get(0).outcome());

        // Scenario 2: Pull /v1 (A/1 and B/1 both have code R1) -> T1 links ONLY to A/1
        PullResult pullV1 = service.pullWindow("A", reqKey, "/v1");
        assertEquals("PUBLISHED", pullV1.status());
        assertEquals(2, pullV1.validCount());
        List<RelationView> activeAfterV1 = service.listRelations("A", false);
        assertTrue(activeAfterV1.stream().anyMatch(r -> r.toEntityId().equals(taskId) && "1".equals(r.fromExternalId())));

        // Scenario J: Pull /interrupted (page 2 returns 503) -> FAILED, previous link untouched
        PullResult interrupted = service.pullWindow("A", reqKey, "/interrupted");
        assertEquals("FAILED", interrupted.status());
        assertEquals(
                1,
                service.listRelations("A", false).stream()
                        .filter(r -> r.toEntityId().equals(taskId))
                        .count());

        // Scenario 3: Push e2 (rev=2 -> R2) then stale e3 (rev=1 -> R1)
        JsonNode e2 = json("{\"eventId\":\"e2\",\"revision\":2,\"task\":{\"id\":\"T1\",\"project\":\"A\",\"reqRef\":\"R2\",\"state\":\"open\"}}");
        JsonNode e3 = json("{\"eventId\":\"e3\",\"revision\":1,\"task\":{\"id\":\"T1\",\"project\":\"A\",\"reqRef\":\"R1\",\"state\":\"closed\"}}");
        PushResult p2 = service.pushEvents("A", taskKey, List.of(e2, e3));
        assertEquals("APPLIED", p2.events().get(0).outcome());
        assertEquals("STALE", p2.events().get(1).outcome());
        // Old auto relation to A/1 is expired, retained in history
        assertEquals(
                0,
                service.listRelations("A", false).stream()
                        .filter(r -> r.toEntityId().equals(taskId))
                        .count());
        assertTrue(
                service.listRelations("A", true).stream()
                        .anyMatch(r -> r.toEntityId().equals(taskId) && !r.active()));

        // Scenario 4: Pull /v2 (two R2 candidates: A/2 and A/3) -> CONFLICT (no automatic wrong link)
        PullResult pullV2 = service.pullWindow("A", reqKey, "/v2");
        assertEquals("PUBLISHED", pullV2.status());
        assertEquals(4, pullV2.validCount());
        CandidateGroup conflict =
                service.listLinkStates("A").stream().filter(g -> g.toEntityId().equals(taskId)).findFirst().orElseThrow();
        assertEquals("CONFLICT", conflict.linkState());
        assertEquals(2, conflict.options().size());
        assertEquals(
                0,
                service.listRelations("A", false).stream()
                        .filter(r -> r.toEntityId().equals(taskId))
                        .count());

        // Manual LOCK on A/2 -> persists across recompute
        long req2Id =
                conflict.options().stream()
                        .filter(o -> "2".equals(o.fromExternalId()))
                        .findFirst()
                        .orElseThrow()
                        .fromEntityId();
        Decision lock = service.decide(new DecisionReq("A", taskId, req2Id, "LOCK", "tester", "confirmed"));
        assertNotNull(lock.id());

        // Conflicting EXCLUDE without revoking LOCK first must be rejected
        assertThrows(
                RuntimeException.class,
                () -> service.decide(new DecisionReq("A", taskId, req2Id, "EXCLUDE", "tester", "conflict")));

        CandidateGroup locked =
                service.recomputeRelations("A").stream()
                        .filter(g -> g.toEntityId().equals(taskId))
                        .findFirst()
                        .orElseThrow();
        assertEquals("LOCKED", locked.linkState());
        assertEquals(req2Id, locked.lockedFromEntityId());

        // Bidirectional trace
        TraceView taskTrace = service.trace(taskId);
        assertEquals(1, taskTrace.incoming().stream().filter(RelationView::active).count());
        assertEquals("LOCKED", taskTrace.incoming().stream().filter(RelationView::active).findFirst().orElseThrow().origin());
        assertNotNull(taskTrace.sourceBatch());

        TraceView reqTrace = service.trace(req2Id);
        assertTrue(reqTrace.outgoing().stream().anyMatch(r -> r.active() && r.toEntityId().equals(taskId)));
    }

    @Test
    void scenarioB_qualityQuarantine_thenCleanReplay() {
        String reqKey = "qreq-" + UUID.randomUUID().toString().substring(0, 6);
        service.createInstance(new PlatformModels.CreateInstanceReq(reqKey, "Q", "REST_PULL", simBaseUrl, "main", "Requirement"));

        PullResult bad = service.pullWindow("Q", reqKey, "/quality");
        assertEquals("PUBLISHED", bad.status());
        assertEquals(98, bad.validCount());
        assertEquals(2, bad.issueCount());
        assertEquals(98, service.listEntities("Q", "REQUIREMENT").size());
        assertEquals(2, service.listIssues("Q").stream().filter(i -> "OPEN".equals(i.status())).count());

        PullResult clean = service.pullWindow("Q", reqKey, "/quality/clean");
        assertEquals("PUBLISHED", clean.status());
        assertEquals(100, clean.validCount());
        assertEquals(0, clean.issueCount());
        assertEquals(100, service.listEntities("Q", "REQUIREMENT").size());
        assertEquals(0, service.listIssues("Q").stream().filter(i -> "OPEN".equals(i.status())).count());
    }

    @Test
    void scenario5_ruleDraftPreviewPublishRollback_and_dynamicMappingDict() throws Exception {
        String proj = "M" + UUID.randomUUID().toString().substring(0, 4);
        String taskKey = "tasks-" + proj;
        service.createInstance(new PlatformModels.CreateInstanceReq(taskKey, proj, "HTTP_PUSH", simBaseUrl, "main", "Task"));

        // 1. Static validation rejects duplicate target field
        String badMap = """
                {"targetType":"TASK","fields":[
                  {"from":"id","to":"externalId","type":"string","required":true,"trim":false,"dictionary":{}},
                  {"from":"code","to":"externalId","type":"string","required":true,"trim":false,"dictionary":{}}
                ]}""";
        assertThrows(
                RuntimeException.class,
                () -> service.saveRuleDraft(new PlatformModels.SaveRuleDraftReq(proj, "MAPPING", "task-map", badMap, "bad")));

        // 2. Preview custom dictionary mapping (open->PENDING, in_progress->DOING, closed->DONE) without persisting
        String customMap = """
                {"targetType":"TASK","fields":[
                  {"from":"id","to":"externalId","type":"string","required":true,"trim":false,"dictionary":{}},
                  {"from":"project","to":"project","type":"string","required":true,"trim":false,"dictionary":{}},
                  {"from":"reqRef","to":"reqRef","type":"string","required":false,"trim":true,"dictionary":{}},
                  {"from":"state","to":"status","type":"string","required":true,"trim":true,"dictionary":{"open":"PENDING","in_progress":"DOING","closed":"DONE"}}
                ]}""";
        var preview =
                service.previewMapping(
                        new PlatformModels.PreviewMappingReq(
                                customMap,
                                "{\"id\":\"T9\",\"project\":\"" + proj + "\",\"reqRef\":\" R2 \",\"state\":\"in_progress\"}"));
        assertTrue(preview.valid());
        assertTrue(preview.samples().get(0).ok());
        assertEquals("DOING", preview.samples().get(0).mapped().get("status"));

        // Save draft -> publish v2 -> push event using new dictionary value
        var mapDraft = service.saveRuleDraft(new PlatformModels.SaveRuleDraftReq(proj, "MAPPING", "task-map", customMap, "add DOING"));
        assertEquals("v2", mapDraft.versionLabel());
        assertEquals("DRAFT", mapDraft.status());
        var mapPub = service.publishRule(mapDraft.id(), new PlatformModels.PublishRuleReq("tester", "release v2"));
        assertTrue(mapPub.active());

        JsonNode ev = json("{\"eventId\":\"em1\",\"revision\":1,\"task\":{\"id\":\"T9\",\"project\":\"" + proj + "\",\"reqRef\":\" R2 \",\"state\":\"in_progress\"}}");
        PushResult pushed = service.pushEvents(proj, taskKey, List.of(ev));
        assertEquals("APPLIED", pushed.events().get(0).outcome());
        long taskId = pushed.events().get(0).entityId();
        assertEquals("DOING", service.listEntities(proj, "TASK").get(0).status());

        // 3. Scenario 5: relation rule v2 excludes R2, auto link drops, then rollback to v1 creates immutable v3
        String relV2 = """
                {"fromType":"REQUIREMENT","toType":"TASK","relationType":"IMPLEMENTED_BY",
                 "cardinality":"1:N","matchFromField":"code","matchToField":"reqRef","excludeMatchValues":["R2"]}""";
        var reqKey = "req-" + proj;
        service.createInstance(new PlatformModels.CreateInstanceReq(reqKey, proj, "REST_PULL", simBaseUrl, "main", "Requirement"));
        // Seed one matching requirement directly via push/pull using existing project isolation -> use repo rule on A
        var relDraft = service.saveRuleDraft(new PlatformModels.SaveRuleDraftReq(proj, "RELATION", "req-by-task", relV2, "exclude R2"));
        assertEquals("v2", relDraft.versionLabel());
        var relPreview = service.previewRelation(new PlatformModels.PreviewRelationReq(proj, relV2));
        assertEquals("UNMATCHED", relPreview.stream().filter(g -> g.toEntityId().equals(taskId)).findFirst().orElseThrow().linkState());
        var relPub = service.publishRule(relDraft.id(), new PlatformModels.PublishRuleReq("tester", "exclude R2"));
        assertTrue(relPub.active());

        var rolled = service.rollbackRule(proj, "RELATION", "req-by-task", "v1", "tester");
        assertEquals("v3", rolled.versionLabel());
        assertEquals("v1", rolled.basedOnVersion());
        assertTrue(rolled.active());

        var history = service.listRuleDefs(proj, "RELATION", "req-by-task");
        assertEquals(3, history.size());
        assertEquals(List.of("v3", "v2", "v1"), history.stream().map(PlatformModels.RuleDefinition::versionLabel).toList());
    }
}
