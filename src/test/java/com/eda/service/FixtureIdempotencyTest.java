package com.eda.service;

import com.eda.connector.drop.LocalDropConnector;
import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.ExtractionRequest;
import com.eda.domain.model.ExtractionScope;
import com.eda.exception.ConcurrentExtractionException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"eda.fixture-queue-auto=false",
        "spring.datasource.url=jdbc:h2:mem:edaidem;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
        "eda.snapshot.store-dir=target/idem-work/snapshots","eda.snapshot.drop-dir=target/idem-work/drop"})
@ActiveProfiles("test")
class FixtureIdempotencyTest {
    @Autowired ExtractionService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired FixtureDeliveryCoordinator coordinator;
    @Autowired com.eda.persistence.RunRepository runs;

    private final java.util.Set<String> prepared = new java.util.HashSet<>();

    private long enqueue(String scope) {
        var request = new ExtractionRequest(LocalDropConnector.DEFAULT_DATA_SOURCE_ID,
                new ExtractionScope(scope), ExtractionType.FULL, TriggerType.MANUAL);
        var run = new com.eda.domain.model.ExtractionRun(request.dataSourceId(), scope,
                request.type(), request.triggerType());
        if (prepared.add(scope)) coordinator.prepareLane(request);
        runs.insert(run);
        coordinator.register(run.id(), request);
        return run.id();
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void failedLaneCannotCrowdOutAnotherLane() {
        String blocked = "blocked-" + UUID.randomUUID();
        long first = enqueue(blocked);
        assertTrue(runs.failRequested(first, "test"));
        for (int i = 0; i < 101; i++) enqueue(blocked);
        long ready = enqueue("ready-" + UUID.randomUUID());
        assertTrue(coordinator.requested(100).contains(ready));
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void recentLimitCountsOnlyVisibleRunsAcrossPages() {
        String visible = "visible-" + UUID.randomUUID();
        long first = enqueue(visible);
        for (int i = 0; i < 101; i++) enqueue("hidden");
        var page = service.recent(1, run -> visible.equals(run.scopeKey()));
        assertEquals(1, page.size());
        assertEquals(first, page.get(0).id());
    }

    @Test
    void scopedClientKeyReplaysSameGlobalRequestAndDifferentBodyConflicts() throws Exception {
        String scope="idem-"+UUID.randomUUID();
        var request=new ExtractionRequest(LocalDropConnector.DEFAULT_DATA_SOURCE_ID,new ExtractionScope(scope),ExtractionType.FULL,TriggerType.MANUAL);
        String key=UUID.randomUUID().toString();
        var pool=Executors.newFixedThreadPool(2);
        var begin=new CountDownLatch(1);
        long a;
        try{
            var first=pool.submit(()->{begin.await();return service.submitIdempotent(request,"principal-a","EXTRACTION_SUBMIT",key);});
            var second=pool.submit(()->{begin.await();return service.submitIdempotent(request,"principal-a","EXTRACTION_SUBMIT",key);});
            begin.countDown();
            a=first.get(15,TimeUnit.SECONDS);
            assertEquals(a,second.get(15,TimeUnit.SECONDS));
        }finally{pool.shutdownNow();}
        var changed=new ExtractionRequest(request.dataSourceId(),request.scope(),ExtractionType.INCREMENTAL,TriggerType.MANUAL);
        assertThrows(ConcurrentExtractionException.class,()->service.submitIdempotent(changed,"principal-a","EXTRACTION_SUBMIT",key));
        long b=service.submitIdempotent(request,"principal-b","EXTRACTION_SUBMIT",key);
        assertNotEquals(a,b);
        var otherScope=new ExtractionRequest(request.dataSourceId(),new ExtractionScope(scope+"-other"),request.type(),request.triggerType());
        long c=service.submitIdempotent(otherScope,"principal-a","EXTRACTION_SUBMIT",key);
        assertNotEquals(a,c);
        assertEquals(3L,jdbc.queryForObject("SELECT COUNT(*) FROM eda_request_idempotency",Long.class));
        assertNotEquals(jdbc.queryForObject("SELECT request_id FROM eda_fixture_plan WHERE run_id=?",String.class,a),
                jdbc.queryForObject("SELECT request_id FROM eda_fixture_plan WHERE run_id=?",String.class,b));
    }
}
