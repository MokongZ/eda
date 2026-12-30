package com.eda.service;

import com.eda.connector.DataSourceConnector;
import com.eda.connector.DataSourceConnectorRegistry;
import com.eda.connector.drop.LocalDropConnector;
import com.eda.delivery.DeliveryPort;
import com.eda.delivery.LoggingDelivery;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.enums.ExtractionStatus;
import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.ExtractionCheckpoint;
import com.eda.domain.model.ExtractionRequest;
import com.eda.domain.model.ExtractionRun;
import com.eda.domain.model.ExtractionScope;
import com.eda.domain.model.SnapshotMeta;
import com.eda.exception.ConcurrentExtractionException;
import com.eda.exception.EdaException;
import com.eda.persistence.ChangeRepository;
import com.eda.persistence.CheckpointRepository;
import com.eda.persistence.RunRepository;
import com.eda.persistence.SnapshotCatalogRepository;
import com.eda.store.SnapshotStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FixtureSafetyTest {
    @TempDir Path tmp;

    private ExtractionService service(DataSourceConnector connector, DeliveryPort delivery,
            boolean enabled, RunRepository runs, CheckpointRepository checkpoints, ChangeRepository changes) {
        var tm=mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenAnswer(call->new org.springframework.transaction.support.SimpleTransactionStatus());
        return new ExtractionService(new DataSourceConnectorRegistry(List.of(connector)),
                mock(SnapshotStore.class), null, delivery, runs, checkpoints, changes,
                mock(SnapshotCatalogRepository.class), tm, enabled,
                coordinatorForSafety());
    }

    private FixtureDeliveryCoordinator coordinatorForSafety() {
        var coordinator=mock(FixtureDeliveryCoordinator.class);
        when(coordinator.renewalInterval()).thenReturn(java.time.Duration.ofMillis(20));
        when(coordinator.load(anyLong())).thenAnswer(call->new FixtureDeliveryCoordinator.Plan(call.getArgument(0),"request",request(),"digest"));
        when(coordinator.claim(any())).thenAnswer(call->new JdbcLaneCoordinator.Attempt(new JdbcLaneCoordinator.LaneKey("ds","A","fixture"),7,1,"batch",1,"owner","digest"));
        return coordinator;
    }

    private ExtractionRequest request() {
        return new ExtractionRequest("ds",new ExtractionScope("A"),ExtractionType.FULL,TriggerType.MANUAL);
    }

    @Test
    void fixtureGateRejectsDisabledAndUnknownImplementationsBeforeAnyWork() {
        var runs=mock(RunRepository.class);
        var cp=mock(CheckpointRepository.class);
        var changes=mock(ChangeRepository.class);
        var local=new LocalDropConnector("ds",tmp);
        assertThrows(EdaException.class,()->service(local,new LoggingDelivery(),false,runs,cp,changes).execute(request()));
        DataSourceConnector external=mock(DataSourceConnector.class);
        when(external.dataSourceId()).thenReturn("ds");
        assertThrows(EdaException.class,()->service(external,new LoggingDelivery(),true,runs,cp,changes).execute(request()));
        DeliveryPort arbitrary=mock(DeliveryPort.class);
        assertThrows(EdaException.class,()->service(local,arbitrary,true,runs,cp,changes).execute(request()));
        verifyNoInteractions(runs,cp,changes,arbitrary);
    }

    @Test
    void lateReplayCannotOverwriteEarlierSuccessfulRun() {
        var runs=mock(RunRepository.class);
        var cp=mock(CheckpointRepository.class);
        var changes=mock(ChangeRepository.class);
        long id=7;
        var old=new ExtractionRun("ds","A",ExtractionType.FULL,TriggerType.MANUAL);
        old.restoreState(id,ExtractionStatus.FAILED,Instant.now(),Instant.now(),"current","previous",0,0,0,"old error");
        var success=new ExtractionRun("ds","A",ExtractionType.FULL,TriggerType.MANUAL);
        success.restoreState(id,ExtractionStatus.SUCCEEDED,Instant.now(),Instant.now(),"current","previous",1,2,3,null);
        // Public replay and worker candidate both observed stale FAILED; owner reacquires after other
        // replay finished, then fresh authoritative row must be SUCCEEDED.
        when(runs.findById(id)).thenReturn(Optional.of(old),Optional.of(old),Optional.of(old),Optional.of(success));
        var checkpoint=new ExtractionCheckpoint("ds","A",AccessMode.DROP);
        checkpoint.id(1L);
        checkpoint.status("RUNNING");
        checkpoint.lastRunId(id);
        checkpoint.lastSuccessSnapshotId("current");
        when(cp.claimExisting("ds","A",AccessMode.DROP,id)).thenReturn(Optional.of(checkpoint));
        when(cp.saveOwned(checkpoint,id)).thenReturn(true);
        var sut=service(new LocalDropConnector("ds",tmp),new LoggingDelivery(),true,runs,cp,changes);
        assertThrows(ConcurrentExtractionException.class,()->sut.replay(id));
        assertEquals(ExtractionStatus.SUCCEEDED,success.status());
        assertEquals(1,success.recordsCreated());
        assertEquals(2,success.recordsUpdated());
        assertEquals(3,success.recordsDeleted());
        assertEquals("current",checkpoint.lastSuccessSnapshotId());
        assertEquals("IDLE",checkpoint.status());
        verify(runs,never()).update(any());
        verify(runs,never()).compareAndSetStatus(anyLong(),any(),any());
        verifyNoInteractions(changes);
    }

    @Test
    void deletionWaitsForPublicationReferenceAndRetainsFailedDeleteCatalog() throws Exception {
        var catalog=mock(SnapshotCatalogRepository.class);
        var runs=mock(RunRepository.class);
        var cp=mock(CheckpointRepository.class);
        var store=mock(SnapshotStore.class);
        when(catalog.findById("snap")).thenReturn(Optional.of(
                SnapshotMeta.ready("snap",1,"ds","A","ignored","sha",1,0)));
        AtomicBoolean publishedRef=new AtomicBoolean();
        when(cp.referencesSnapshot("snap")).thenAnswer(call->publishedRef.get());
        var sut=new SnapshotMaintenanceService(catalog,cp,store,runs);
        var pool=Executors.newSingleThreadExecutor();
        try {
            var entered=new CountDownLatch(1);
            java.util.concurrent.Future<Boolean> deletion;
            // This is the same monitor used from store.ingest through the DB-reference transaction.
            synchronized(SnapshotLifecycle.MONITOR) {
                deletion=pool.submit(()->{entered.countDown();return sut.delete("snap");});
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                assertFalse(deletion.isDone());
                publishedRef.set(true);
            }
            var failure=assertThrows(java.util.concurrent.ExecutionException.class,()->deletion.get(5,TimeUnit.SECONDS));
            assertInstanceOf(ConcurrentExtractionException.class,failure.getCause());
            verify(store,never()).delete(anyString());
            verify(catalog,never()).deleteById(anyString());
            publishedRef.set(false);
            doThrow(new EdaException("simulated storage failure")).when(store).delete("snap");
            assertThrows(EdaException.class,()->sut.delete("snap"));
            verify(catalog,never()).deleteById("snap");
        } finally {pool.shutdownNow();}
    }
    @Test
    void failedReferenceTransactionDoesNotPersistNewSnapshotPointer() {
        var runs=mock(RunRepository.class);
        var cpRepo=mock(CheckpointRepository.class);
        var changes=mock(ChangeRepository.class);
        var catalog=mock(SnapshotCatalogRepository.class);
        var store=mock(SnapshotStore.class);
        var tm=mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenAnswer(call->new org.springframework.transaction.support.SimpleTransactionStatus());
        var coordinator=coordinatorForSafety();
        var lane=new JdbcLaneCoordinator.LaneKey("ds","A","offline-fixture");
        var attempt=new JdbcLaneCoordinator.Attempt(lane,7,1,"batch",1,"owner","digest");
        when(coordinator.claim(any())).thenReturn(attempt);
        var local=new LocalDropConnector("ds",tmp);
        com.eda.store.SnapshotRawWriter.write(tmp.resolve("snapshot_A"),"batch","A",List.of(),10);
        var ref=new java.util.concurrent.atomic.AtomicReference<ExtractionRun>();
        doAnswer(call->{ExtractionRun run=call.getArgument(0);run.id(7L);ref.set(run);return null;}).when(runs).insert(any());
        when(runs.findById(7L)).thenAnswer(call->Optional.of(ref.get()));
        when(runs.compareAndSetStatus(anyLong(),any(),any())).thenReturn(true);
        var cp=new ExtractionCheckpoint("ds","A",AccessMode.DROP);
        cp.id(1L);
        cp.status("RUNNING");
        cp.lastRunId(7L);
        cp.lastSuccessSnapshotId("previous");
        cp.lastAttemptedSnapshotId("old-attempt");
        when(cpRepo.claimExisting("ds","A",AccessMode.DROP,7)).thenReturn(Optional.of(cp));
        when(cpRepo.saveOwned(cp,7)).thenReturn(true);
        var renewed = new CountDownLatch(1);
        Thread worker = Thread.currentThread();
        doAnswer(call -> {
            if (Thread.currentThread() != worker) renewed.countDown();
            return null;
        }).when(coordinator).heartbeat(attempt);
        when(store.ingest(any(),eq(7L),eq("ds"),eq("A")))
                .thenAnswer(call -> {
                    assertTrue(renewed.await(5, TimeUnit.SECONDS), "lease must renew during ingest");
                    return SnapshotMeta.ready("new-unreferenced",7,"ds","A","fixture","sha",0,0);
                });
        doThrow(new EdaException("simulated catalog write failure")).when(catalog).saveIfAbsent(any());
        var sut=new ExtractionService(new DataSourceConnectorRegistry(List.of(local)),store,null,
                new LoggingDelivery(),runs,cpRepo,changes,catalog,tm,true,coordinator);
        ExtractionRun failed;
        try { failed=sut.execute(request()); } finally { sut.shutdown(); }
        assertEquals(ExtractionStatus.FAILED,failed.status());
        assertNull(failed.snapshotId());
        assertEquals("old-attempt",cp.lastAttemptedSnapshotId());
        assertEquals("previous",cp.lastSuccessSnapshotId());
        verifyNoInteractions(changes);
    }
}
