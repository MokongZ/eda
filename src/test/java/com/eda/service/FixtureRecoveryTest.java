package com.eda.service;

import com.eda.connector.drop.LocalDropConnector;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.enums.ExtractionStatus;
import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.ExternalChange;
import com.eda.domain.model.ExternalResource;
import com.eda.domain.model.ExtractionCheckpoint;
import com.eda.domain.model.ExtractionRequest;
import com.eda.domain.model.ExtractionRun;
import com.eda.domain.model.ExtractionScope;
import com.eda.domain.enums.ChangeType;
import com.eda.exception.EdaException;
import com.eda.persistence.ChangeRepository;
import com.eda.persistence.CheckpointRepository;
import com.eda.persistence.RunRepository;
import com.eda.persistence.SnapshotCatalogRepository;
import com.eda.store.SnapshotRawWriter;
import com.eda.store.SnapshotStore;
import com.eda.config.SnapshotProperties;
import com.eda.util.ContentHasher;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"eda.fixture-queue-auto=false",
        "spring.datasource.url=jdbc:h2:mem:edarecovery;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
        "eda.snapshot.store-dir=target/recovery-work/snapshots","eda.snapshot.drop-dir=target/recovery-work/drop"})
@ActiveProfiles("test")
class FixtureRecoveryTest {
    @Autowired ExtractionService service;
    @Autowired FixtureDeliveryCoordinator coordinator;
    @Autowired SnapshotProperties props;
    @Autowired SnapshotStore store;
    @Autowired RunRepository runs;
    @Autowired CheckpointRepository checkpoints;
    @Autowired SnapshotCatalogRepository catalog;
    @Autowired ChangeRepository changes;
    @Autowired JdbcTemplate jdbc;

    private record CrashCase(ExtractionRun run, ExtractionRequest request,
                             JdbcLaneCoordinator.Attempt attempt, Path raw, ExternalResource sample) {}

    private CrashCase prepare(boolean createRaw) {
        String scope="recovery-"+UUID.randomUUID();
        String source=LocalDropConnector.DEFAULT_DATA_SOURCE_ID;
        Path raw=Path.of(props.dropDir()).resolve("snapshot_"+scope);
        var sample=new ExternalResource("module","id","Record","title","body",null,false,null,null,Map.of(),List.of());
        if(createRaw)SnapshotRawWriter.write(raw,"batch",scope,List.of(sample),10);
        var request=new ExtractionRequest(source,new ExtractionScope(scope),ExtractionType.FULL,TriggerType.MANUAL);
        var run=new ExtractionRun(source,scope,ExtractionType.FULL,TriggerType.MANUAL);
        runs.insert(run);
        coordinator.register(run.id(),request);
        var attempt=coordinator.claim(coordinator.load(run.id()));
        return new CrashCase(run,request,attempt,raw,sample);
    }

    private void expire(CrashCase c) {
        jdbc.update("UPDATE eda_lane_state SET lease_until=? WHERE lane_id=?",
                OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1),c.attempt().lane().id());
    }

    private ExtractionRun recover(CrashCase c)throws InterruptedException {
        service.pollQueuedFixtures();
        for(int i=0;i<100;i++){
            var run=runs.findById(c.run().id()).orElseThrow();
            if(run.status()==ExtractionStatus.SUCCEEDED)return run;
            Thread.sleep(100);
        }
        fail("fixture recovery did not finish: "+runs.findById(c.run().id()).orElseThrow().status());
        throw new AssertionError();
    }

    private ExtractionCheckpoint checkpoint(CrashCase c) {
        var cp=checkpoints.claim(c.request().dataSourceId(),c.request().scope().scopeKey(),AccessMode.DROP,c.run().id()).orElseThrow();
        c.run().transitionTo(ExtractionStatus.EXTRACTING);
        runs.update(c.run());
        return cp;
    }

    private void publish(CrashCase c,ExtractionCheckpoint cp) {
        var meta=store.ingest(c.raw(),c.run().id(),c.request().dataSourceId(),c.request().scope().scopeKey());
        catalog.saveIfAbsent(meta);
        cp.lastAttemptedSnapshotId(meta.snapshotId());
        assertTrue(checkpoints.saveOwned(cp,c.run().id()));
        c.run().snapshotId(meta.snapshotId());
        c.run().transitionTo(ExtractionStatus.SNAPSHOT_READY);
        runs.update(c.run());
    }

    @Test
    void recoversAfterLaneClaimBeforeCheckpoint()throws Exception{
        var c=prepare(true);
        expire(c);
        assertEquals(1,recover(c).recordsCreated());
    }

    @Test
    void recoversExtractingWithStaleCheckpointOwner()throws Exception{
        var c=prepare(true);
        checkpoint(c);
        expire(c);
        assertEquals(1,recover(c).recordsCreated());
    }

    @Test
    void recoversPublishedSnapshotWithoutRereadingSource()throws Exception{
        var c=prepare(true);
        var cp=checkpoint(c);
        publish(c,cp);
        // Remove required source metadata in the isolated fixture to prove recovery reads stored snapshot.
        java.nio.file.Files.delete(c.raw().resolve("metadata.json"));
        expire(c);
        var done=recover(c);
        assertEquals(c.run().snapshotId(),done.snapshotId());
        assertEquals(1,done.recordsCreated());
    }

    @Test
    void reconcilesRemoteTerminalReceiptBeforeLocalCommit()throws Exception{
        var c=prepare(true);
        var cp=checkpoint(c);
        publish(c,cp);
        c.run().transitionTo(ExtractionStatus.DIFFING);
        c.run().transitionTo(ExtractionStatus.DELIVERING);
        runs.update(c.run());
        var events=List.of(ExternalChange.ofResource(ChangeType.CREATE,c.sample(),null,ContentHasher.hash(c.sample())));
        changes.saveAll(c.run().id(),"drop",c.request().dataSourceId(),events);
        coordinator.deliver(c.attempt(),c.run().snapshotId(),null); // Receiver finishes; EDA never confirms.
        java.nio.file.Files.delete(c.raw().resolve("metadata.json"));
        expire(c);
        var done=recover(c);
        assertEquals(1,done.recordsCreated());
        assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM fixture_receiver_event WHERE lane_id=?",Long.class,c.attempt().lane().id()));
        assertEquals(1L,jdbc.queryForObject("SELECT last_baseline_sequence FROM eda_lane_state WHERE lane_id=?",Long.class,c.attempt().lane().id()));
    }

    @Test
    void frozenPlanTamperingCannotBeLoaded() {
        var c=prepare(true);
        jdbc.update("UPDATE eda_fixture_plan SET request_json=? WHERE run_id=?", "{}",c.run().id());
        assertThrows(EdaException.class,()->coordinator.load(c.run().id()));
    }
    @Test
    void staleEpochCannotClaimCheckpointAfterNewWorkerFinishes() throws Exception {
        var crashed=prepare(true);
        expire(crashed);
        var completed=recover(crashed);
        assertEquals(ExtractionStatus.SUCCEEDED,completed.status());
        assertThrows(com.eda.exception.ConcurrentExtractionException.class,()->service.claimFencedCheckpoint(
                crashed.attempt(),crashed.request().dataSourceId(),crashed.request().scope().scopeKey(),AccessMode.DROP,completed.id()));
        var cp=checkpoints.findBy(crashed.request().dataSourceId(),crashed.request().scope().scopeKey(),AccessMode.DROP).orElseThrow();
        assertFalse(cp.isRunning());
        assertEquals(completed.snapshotId(),cp.lastSuccessSnapshotId());
    }

    @Test
    void laterAcceptedRunCannotClaimLaneBeforeEarlierAcceptedRun() {
        String scope="fifo-"+UUID.randomUUID();
        String source=LocalDropConnector.DEFAULT_DATA_SOURCE_ID;
        var request=new ExtractionRequest(source,new ExtractionScope(scope),ExtractionType.FULL,TriggerType.MANUAL);
        var first=new ExtractionRun(source,scope,ExtractionType.FULL,TriggerType.MANUAL);
        var second=new ExtractionRun(source,scope,ExtractionType.FULL,TriggerType.MANUAL);
        runs.insert(first);coordinator.register(first.id(),request);
        runs.insert(second);coordinator.register(second.id(),request);
        assertThrows(com.eda.exception.ConcurrentExtractionException.class,()->coordinator.claim(coordinator.load(second.id())));
        var claimed=coordinator.claim(coordinator.load(first.id()));
        assertEquals(first.id(),claimed.runId());
    }
}
