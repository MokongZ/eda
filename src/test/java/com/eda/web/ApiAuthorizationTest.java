package com.eda.web;

import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.ExtractionRun;
import com.eda.persistence.RunRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties={
        "eda.fixture-queue-auto=false",
        "eda.security.allow-test-fixture=false",
        "eda.security.tokens[0].principal-id=viewer",
        "eda.security.tokens[0].sha256=32426c67068378a3b7f4dd50d7e58ec342abe4fcb9f3adf38383b55201d9770e",
        "eda.security.tokens[0].roles[0]=OBSERVER",
        "eda.security.tokens[0].grants[0].source=local-drop",
        "eda.security.tokens[0].grants[0].scope=A",
        "eda.security.tokens[0].grants[0].target=offline-fixture-v1",
        "eda.security.tokens[1].principal-id=writer-one",
        "eda.security.tokens[1].sha256=d7ca5a7c5da66ed9d07891236966c17c90b871c36b5742a771ebe8e938663905",
        "eda.security.tokens[1].roles[0]=INGESTOR",
        "eda.security.tokens[1].grants[0].source=local-drop",
        "eda.security.tokens[1].grants[0].scope=A-idem",
        "eda.security.tokens[1].grants[0].target=offline-fixture-v1",
        "eda.security.tokens[2].principal-id=writer-two",
        "eda.security.tokens[2].sha256=07eccdd7b2511e8fb4fe529c5a43bf68b3a6326bf4387e33d7b4a36a8a64f601",
        "eda.security.tokens[2].roles[0]=INGESTOR",
        "eda.security.tokens[2].grants[0].source=local-drop",
        "eda.security.tokens[2].grants[0].scope=A-idem",
        "eda.security.tokens[2].grants[0].target=offline-fixture-v1",
        "spring.datasource.url=jdbc:h2:mem:edasecurity;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
        "eda.snapshot.store-dir=target/security-work/snapshots",
        "eda.snapshot.drop-dir=target/security-work/drop"})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ApiAuthorizationTest {
    private static final String HEADER="Bearer fixture-observer-token-2026-test";
    @Autowired MockMvc mvc;
    @Autowired RunRepository runs;
    @Autowired com.eda.service.FixtureDeliveryCoordinator coordinator;
    @Autowired com.eda.service.ExtractionService service;
    @Autowired com.eda.config.SnapshotProperties snapshotProperties;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test
    void authAndRoleAndScopeAreEnforced() throws Exception {
        mvc.perform(get("/api/extractions")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/extractions").header("Authorization","Bearer wrong")).andExpect(status().isUnauthorized());
        var visible=new ExtractionRun("local-drop","A",ExtractionType.FULL,TriggerType.MANUAL);
        var hidden=new ExtractionRun("local-drop","B",ExtractionType.FULL,TriggerType.MANUAL);
        runs.insert(visible);runs.insert(hidden);
        coordinator.register(visible.id(),new com.eda.domain.model.ExtractionRequest("local-drop",new com.eda.domain.model.ExtractionScope("A"),ExtractionType.FULL,TriggerType.MANUAL));
        coordinator.register(hidden.id(),new com.eda.domain.model.ExtractionRequest("local-drop",new com.eda.domain.model.ExtractionScope("B"),ExtractionType.FULL,TriggerType.MANUAL));
        var legacy=new ExtractionRun("local-drop","A",ExtractionType.FULL,TriggerType.MANUAL);runs.insert(legacy);
        mvc.perform(get("/api/extractions/"+visible.id()).header("Authorization",HEADER)).andExpect(status().isOk());
        mvc.perform(get("/api/extractions/"+hidden.id()).header("Authorization",HEADER)).andExpect(status().isNotFound());
        mvc.perform(get("/api/extractions/"+legacy.id()).header("Authorization",HEADER)).andExpect(status().isNotFound());
        mvc.perform(post("/api/extractions").header("Authorization",HEADER)
                .contentType("application/json").content("{\"scopeKey\":\"A\"}")).andExpect(status().isForbidden());
        mvc.perform(post("/api/extractions/"+visible.id()+"/retry").header("Authorization",HEADER)).andExpect(status().isForbidden());
        mvc.perform(post("/api/extractions/999999/retry").header("Authorization",HEADER)).andExpect(status().isForbidden());
        var raw=java.nio.file.Path.of(snapshotProperties.dropDir()).resolve("snapshot_B_private");
        com.eda.store.SnapshotRawWriter.write(raw,"private-b","B",java.util.List.of(),10);
        service.pollQueuedFixtures();
        for(int i=0;i<100&&runs.findById(visible.id()).orElseThrow().status()!=com.eda.domain.enums.ExtractionStatus.FAILED;i++)Thread.sleep(100);
        org.junit.jupiter.api.Assertions.assertEquals(com.eda.domain.enums.ExtractionStatus.FAILED,runs.findById(visible.id()).orElseThrow().status());
        String response=mvc.perform(get("/api/extractions/"+visible.id()).header("Authorization",HEADER)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        org.junit.jupiter.api.Assertions.assertFalse(response.contains("snapshot_B_private"));
        org.junit.jupiter.api.Assertions.assertFalse(response.contains("target/security-work"));
    }
    @Test
    void acceptedIdempotencyIsScopedToAuthenticatedPrincipalAndBody() throws Exception {
        String key=java.util.UUID.randomUUID().toString();
        long before=jdbc.queryForObject("SELECT COUNT(*) FROM eda_request_idempotency",Long.class);
        String body="{\"scopeKey\":\"A-idem\",\"type\":\"FULL\"}";
        mvc.perform(post("/api/extractions").header("Authorization",HEADER).header("Idempotency-Key",key)
                .contentType("application/json").content(body)).andExpect(status().isForbidden());
        org.junit.jupiter.api.Assertions.assertEquals(before,jdbc.queryForObject("SELECT COUNT(*) FROM eda_request_idempotency",Long.class));
        String one="Bearer fixture-writer-one-2026-test", two="Bearer fixture-writer-two-2026-test";
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        long first=mapper.readTree(mvc.perform(post("/api/extractions").header("Authorization",one).header("Idempotency-Key",key)
                .contentType("application/json").content(body)).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString()).path("runId").asLong();
        long repeat=mapper.readTree(mvc.perform(post("/api/extractions").header("Authorization",one).header("Idempotency-Key",key)
                .contentType("application/json").content(body)).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString()).path("runId").asLong();
        org.junit.jupiter.api.Assertions.assertEquals(first,repeat);
        mvc.perform(post("/api/extractions").header("Authorization",one).header("Idempotency-Key",key)
                .contentType("application/json").content("{\"scopeKey\":\"A-idem\",\"type\":\"INCREMENTAL\"}")).andExpect(status().isConflict());
        long second=mapper.readTree(mvc.perform(post("/api/extractions").header("Authorization",two).header("Idempotency-Key",key)
                .contentType("application/json").content(body)).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString()).path("runId").asLong();
        org.junit.jupiter.api.Assertions.assertNotEquals(first,second);
        org.junit.jupiter.api.Assertions.assertEquals(before+2,jdbc.queryForObject("SELECT COUNT(*) FROM eda_request_idempotency",Long.class));
    }
}
