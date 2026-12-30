package com.eda.service;

import com.eda.connector.DataSourceConnector;
import com.eda.connector.DataSourceConnectorRegistry;
import com.eda.connector.drop.LocalDropConnector;
import com.eda.delivery.DeliveryPort;
import com.eda.delivery.LoggingDelivery;
import com.eda.diff.ChangeDetector;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.enums.ExtractionStatus;
import com.eda.domain.enums.ExtractionTaskStatus;
import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.ExternalChange;
import com.eda.domain.model.ExtractionCheckpoint;
import com.eda.domain.model.ExtractionRequest;
import com.eda.domain.model.ExtractionRun;
import com.eda.domain.model.ExtractionScope;
import com.eda.domain.model.ExtractionTask;
import com.eda.domain.model.SnapshotMeta;
import com.eda.exception.ConcurrentExtractionException;
import com.eda.exception.EdaException;
import com.eda.persistence.ChangeRepository;
import com.eda.persistence.CheckpointRepository;
import com.eda.persistence.RunRepository;
import com.eda.persistence.SnapshotCatalogRepository;
import com.eda.store.SnapshotStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Core extraction orchestration engine.
 *
 * <p>State machine: {@code REQUESTED -> EXTRACTING -> SNAPSHOT_READY -> DIFFING -> DELIVERING ->
 * SUCCEEDED} (any failure transitions to {@code FAILED}). Failed runs with an ingested snapshot can
 * be replayed from {@code SNAPSHOT_READY} without re-hitting the external data source.
 */
@Service
public class ExtractionService {

    private static final Logger log = LoggerFactory.getLogger(ExtractionService.class);
    private static final long POLL_INTERVAL_MS = 500L;
    private static final long EXTRACTION_TIMEOUT_NANOS = java.time.Duration.ofMinutes(30).toNanos();

    private final DataSourceConnectorRegistry connectors;
    private final SnapshotStore store;
    private final ChangeDetector detector;
    private final DeliveryPort delivery;
    private final RunRepository runRepo;
    private final CheckpointRepository cpRepo;
    private final ChangeRepository changeRepo;
    private final SnapshotCatalogRepository snapshotCatalog;
    private final TransactionTemplate transactions;
    private final boolean fixtureMode;
    private final FixtureDeliveryCoordinator coordinator;
    @Value("${eda.change-stage.max-rows:50000000}") private long maxStageRows=50_000_000L;
    @Value("${eda.change-stage.max-bytes:2147483648}") private long maxStageBytes=2L*1024*1024*1024;
    @Value("${eda.change-stage.max-batches:100000}") private int maxStageBatches=100_000;
    private final java.util.Set<Long> active = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ScheduledExecutorService renewals =
            java.util.concurrent.Executors.newScheduledThreadPool(2, task -> {
                Thread thread = new Thread(task, "eda-lease-renewal");
                thread.setDaemon(true);
                return thread;
            });

    private final ExecutorService executor = new java.util.concurrent.ThreadPoolExecutor(2,2,0L,
            java.util.concurrent.TimeUnit.MILLISECONDS,new java.util.concurrent.ArrayBlockingQueue<>(100));

    public ExtractionService(
            DataSourceConnectorRegistry connectors,
            SnapshotStore store,
            ChangeDetector detector,
            DeliveryPort delivery,
            RunRepository runRepo,
            CheckpointRepository cpRepo,
            ChangeRepository changeRepo,
            SnapshotCatalogRepository snapshotCatalog,
            PlatformTransactionManager transactionManager,
            @Value("${eda.fixture-mode:false}") boolean fixtureMode,
            FixtureDeliveryCoordinator coordinator) {
        this.connectors = connectors;
        this.store = store;
        this.detector = detector;
        this.delivery = delivery;
        this.runRepo = runRepo;
        this.cpRepo = cpRepo;
        this.changeRepo = changeRepo;
        this.snapshotCatalog = snapshotCatalog;
        this.transactions = new TransactionTemplate(transactionManager);
        this.fixtureMode = fixtureMode;
        this.coordinator = coordinator;
    }

    public long submit(ExtractionRequest request) {
        requireFixtureExecution(request.dataSourceId());
        ExtractionRun run = persist(request);
        dispatch(run.id());
        return run.id();
    }

    public long submitIdempotent(ExtractionRequest request,String principal,String operation,String key) {
        if(key==null)return submit(request);
        requireFixtureExecution(request.dataSourceId());
        long runId=coordinator.acceptIdempotent(request,principal,operation,key,()->{
            ExtractionRun run=newRun(request);
            runRepo.insert(run);
            coordinator.register(run.id(),request);
            return run.id();
        });
        var current=runRepo.findById(runId).orElseThrow();
        if(current.status()==ExtractionStatus.REQUESTED)dispatch(runId);
        return runId;
    }

    public Optional<Long> submitIfIdle(ExtractionRequest request) {
        AccessMode mode = resolveAccessMode(request.dataSourceId());
        ExtractionCheckpoint cp =
                cpRepo.findBy(request.dataSourceId(), request.scope().scopeKey(), mode).orElse(null);
        if (cp != null && cp.isRunning()) {
            return Optional.empty();
        }
        return Optional.of(submit(request));
    }

    public ExtractionRun execute(ExtractionRequest request) {
        requireFixtureExecution(request.dataSourceId());
        coordinator.prepareLane(request);
        ExtractionRun run = transactions.execute(status -> {
            ExtractionRun created = newRun(request);
            runRepo.insert(created);
            coordinator.register(created.id(), request);
            active.add(created.id());
            return created;
        });
        try {
            return runExisting(run.id(), request);
        } finally {
            active.remove(run.id());
        }
    }

    public ExtractionRun replay(long runId) {
        ExtractionRun run =
                runRepo.findById(runId)
                        .orElseThrow(() -> new EdaException("run not found: " + runId));
        requireFixtureExecution(run.dataSourceId());
        if (run.status() != ExtractionStatus.FAILED) {
            throw new EdaException(
                    "replay only allowed for FAILED run, current=" + run.status());
        }
        FixtureDeliveryCoordinator.Plan plan = coordinator.load(runId);
        if (!active.add(runId)) throw new ConcurrentExtractionException("run is already active");
        try {
            return runExisting(runId, plan.request());
        } finally {
            active.remove(runId);
        }
    }

    private ExtractionRun persist(ExtractionRequest request) {
        coordinator.prepareLane(request);
        return transactions.execute(status -> {
            ExtractionRun run = newRun(request);
            runRepo.insert(run);
            coordinator.register(run.id(), request);
            return run;
        });
    }

    private void dispatch(long runId) {
        if (!active.add(runId)) return;
        try {
            executor.execute(() -> {
                try {
                    var plan = coordinator.load(runId);
                    requireFixtureExecution(plan.request().dataSourceId());
                    runExisting(runId,plan.request());
                } catch (ConcurrentExtractionException queued) {
                    // Durable REQUESTED work can be picked up by the next poll.
                } catch (RuntimeException failure) {
                    log.warn("fixture queue dispatch paused for run {}",runId);
                } finally {
                    active.remove(runId);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException full) {
            active.remove(runId); // Durable plan remains REQUESTED.
        }
    }

    @org.springframework.beans.factory.annotation.Value("${eda.fixture-queue-auto:true}")
    private boolean autoPoll;

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 1000)
    public void scheduledFixturePoll() { if(autoPoll) pollQueuedFixtures(); }

    public void pollQueuedFixtures() {
        if (fixtureMode && delivery.getClass()==LoggingDelivery.class) {
            coordinator.requested(100).forEach(this::dispatch);
        }
    }

    @jakarta.annotation.PreDestroy
    public void shutdown() {executor.shutdownNow(); renewals.shutdownNow();}

    /** Fixture-only manual abort. Never consume a pending sequence without a receiver terminal receipt. */
    public ExtractionRun abortFailed(long runId) {
        var current = runRepo.findById(runId).orElseThrow(() -> new EdaException("run not found"));
        requireFixtureExecution(current.dataSourceId());
        if (current.status()==ExtractionStatus.CANCELLED) return current;
        if (current.status()!=ExtractionStatus.FAILED || !active.add(runId)) {
            throw new ConcurrentExtractionException("only inactive failed fixture runs can be aborted");
        }
        try {
            AccessMode mode=resolveAccessMode(current.dataSourceId());
            var owner=coordinator.claim(coordinator.load(runId));
            ExtractionCheckpoint cp;
            try {
                cp=claimFencedCheckpoint(owner,current.dataSourceId(),current.scopeKey(),mode,runId);
            } catch(RuntimeException failure) {
                releaseQuietly(owner,failure);
                throw failure;
            }
            try {
                var run=runRepo.findById(runId).orElseThrow();
                if (run.status()!=ExtractionStatus.FAILED) {
                    throw new ConcurrentExtractionException("run state changed");
                }
                var receipt=coordinator.abort(owner);
                if(receipt.kind()!=com.eda.delivery.protocol.ReceiverProtocol.TerminalKind.ABORTED) {
                    throw new ConcurrentExtractionException("receiver did not confirm abort");
                }
                run.restoreState(run.id(),ExtractionStatus.CANCELLED,run.startedAt(),java.time.Instant.now(),
                        run.snapshotId(),run.previousSnapshotId(),run.recordsCreated(),run.recordsUpdated(),
                        run.recordsDeleted(),"fixture abort confirmed");
                cp.status("IDLE");
                transactions.executeWithoutResult(status -> {
                    if(coordinator.confirm(owner,receipt)!=JdbcLaneCoordinator.Confirmation.NEWLY_CONFIRMED
                            || !cpRepo.saveOwned(cp,runId)) {
                        throw new ConcurrentExtractionException("abort confirmation ownership lost");
                    }
                    runRepo.update(run);
                });
                return run;
            } catch (RuntimeException failure) {
                transactions.executeWithoutResult(status->{
                    coordinator.heartbeat(owner);
                    cp.status("IDLE");
                    if(!cpRepo.saveOwned(cp,runId)) throw new ConcurrentExtractionException("checkpoint ownership lost");
                    coordinator.release(owner);
                });
                throw failure;
            }
        } finally {
            active.remove(runId);
        }
    }

    public java.util.Optional<String> targetOf(long runId){return coordinator.targetOf(runId);}

    public boolean ownsBundle(String ref,String source,String scope,String target){return coordinator.ownsBundle(ref,source,scope,target);}

    public ExtractionRun getRun(long runId) {
        return runRepo.findById(runId).orElse(null);
    }

    public List<ExtractionRun> recent(int limit, java.util.function.Predicate<ExtractionRun> visible) {
        return runRepo.recent(limit, visible);
    }

    public List<ExtractionRun> recent(int limit) {
        return runRepo.recent(limit);
    }

    /** Compatibility for small offline tests/inspection only. HTTP uses cursor paging. */
    public List<ExternalChange> changesOf(long runId) {
        return changeRepo.findByRunId(runId);
    }

    public List<ChangeRepository.ChangeRow> changePage(long runId,int phase,long afterId,int limit) {
        return changeRepo.pageByRunId(runId,phase,afterId,limit);
    }

    private void requireFixtureExecution(String dataSourceId) {
        DataSourceConnector connector = connectors.require(dataSourceId);
        if (!fixtureMode || connector.getClass() != LocalDropConnector.class
                || delivery.getClass() != LoggingDelivery.class) {
            throw new EdaException("execution disabled: authoritative source and transactional receiver are not configured; only explicit local logging fixtures are enabled");
        }
    }

    private ExtractionRun newRun(ExtractionRequest request) {
        return new ExtractionRun(
                request.dataSourceId(),
                request.scope().scopeKey(),
                resolveEffectiveType(request),
                request.triggerType());
    }

    private ExtractionType resolveEffectiveType(ExtractionRequest request) {
        ExtractionType requested = request.type() == null ? ExtractionType.FULL : request.type();
        if (requested != ExtractionType.INCREMENTAL) {
            return requested;
        }
        AccessMode mode = resolveAccessMode(request.dataSourceId());
        ExtractionCheckpoint cp =
                cpRepo.findBy(request.dataSourceId(), request.scope().scopeKey(), mode).orElse(null);
        if (cp == null || cp.lastSuccessSnapshotId() == null) {
            log.warn(
                    "INCREMENTAL requested for scope {} but no baseline exists -> downgrading to FULL",
                    request.scope().scopeKey());
            return ExtractionType.FULL;
        }
        return ExtractionType.INCREMENTAL;
    }

    private AccessMode resolveAccessMode(String dataSourceId) {
        try {
            return connectors.require(dataSourceId).accessMode();
        } catch (EdaException e) {
            return AccessMode.CUSTOM;
        }
    }

    private String resolveSourceSystem(String dataSourceId) {
        try {
            return connectors.require(dataSourceId).sourceSystem();
        } catch (EdaException e) {
            return "unknown";
        }
    }

    private ExtractionRun runExisting(long runId, ExtractionRequest request) {
        // The durable lane epoch is the authority. A process restart may leave the old
        // checkpoint row RUNNING; only the owner of the same pending logical batch may adopt it.
        FixtureDeliveryCoordinator.Plan plan=coordinator.load(runId);
        if(!request.equals(plan.request()))throw new EdaException("execution request differs from frozen plan");
        ExtractionRun candidate = runRepo.findById(runId)
                .orElseThrow(() -> new EdaException("run not found: " + runId));
        if(candidate.status()==ExtractionStatus.SUCCEEDED || candidate.status()==ExtractionStatus.CANCELLED)
            throw new ConcurrentExtractionException("run already terminal");
        AccessMode mode = resolveAccessMode(candidate.dataSourceId());
        JdbcLaneCoordinator.Attempt attempt=coordinator.claim(plan);
        ExtractionCheckpoint cp;
        try {
            cp=claimFencedCheckpoint(attempt,candidate.dataSourceId(),candidate.scopeKey(),mode,runId);
        } catch (RuntimeException unavailable) {
            releaseQuietly(attempt,unavailable);
            throw unavailable;
        }
        ExtractionRun run=runRepo.findById(runId).orElse(null);
        boolean extract=run!=null && run.snapshotId()==null;
        boolean admissible=run!=null && run.status()!=ExtractionStatus.SUCCEEDED && run.status()!=ExtractionStatus.CANCELLED
                && (run.status()==ExtractionStatus.REQUESTED
                    || java.util.Objects.equals(run.previousSnapshotId(),cp.lastSuccessSnapshotId()));
        ExtractionStatus next=extract?ExtractionStatus.EXTRACTING:ExtractionStatus.SNAPSHOT_READY;
        final String committedBaseline=cp.lastSuccessSnapshotId();
        if(!admissible) {
            transactions.executeWithoutResult(status->{
                coordinator.heartbeat(attempt);
                cp.status("IDLE");
                if(!cpRepo.saveOwned(cp,runId))throw new ConcurrentExtractionException("checkpoint ownership lost");
                coordinator.release(attempt);
            });
            throw new ConcurrentExtractionException("run state or pinned baseline changed");
        }
        boolean changed=Boolean.TRUE.equals(transactions.execute(status->{
            coordinator.heartbeat(attempt);
            ExtractionStatus expected=run.status();
            if(!runRepo.compareAndSetStatus(runId,expected,next))return false;
            // The previous snapshot reference must be written in the same transaction as the
            // first status change, so recovery cannot mistake an unpinned run for a NEW baseline.
            String previous=expected==ExtractionStatus.REQUESTED?committedBaseline:run.previousSnapshotId();
            run.restoreState(run.id(),next,run.startedAt(),null,run.snapshotId(),previous,
                    run.recordsCreated(),run.recordsUpdated(),run.recordsDeleted(),null);
            runRepo.update(run);
            return true;
        }));
        if(!changed) {
            transactions.executeWithoutResult(status->{
                coordinator.heartbeat(attempt);
                cp.status("IDLE");
                if(!cpRepo.saveOwned(cp,runId))throw new ConcurrentExtractionException("checkpoint ownership lost");
                coordinator.release(attempt);
            });
            throw new ConcurrentExtractionException("run state changed");
        }
        // Ingest, sorting and unchanged diffs can run for a full lease without a batch write.
        long interval = coordinator.renewalInterval().toMillis();
        var renewal = renewals.scheduleWithFixedDelay(() -> {
            try {
                coordinator.heartbeat(attempt);
            } catch (ConcurrentExtractionException lost) {
                // Stop this timer. Every durable write still rechecks the attempt fence.
                throw lost;
            } catch (RuntimeException transientFailure) {
                log.warn("Lease renewal failed for run {}, will retry", runId);
            }
        }, interval, interval, java.util.concurrent.TimeUnit.MILLISECONDS);
        try {
            if (extract) {
                Path rawDir = extractAndRetrieve(run, request, runId, attempt);
                SnapshotMeta meta;
                synchronized (SnapshotLifecycle.MONITOR) {
                    meta = store.ingest(rawDir, runId, run.dataSourceId(), run.scopeKey());
                    String oldRunSnapshot = run.snapshotId();
                    String oldAttempted = cp.lastAttemptedSnapshotId();
                    run.snapshotId(meta.snapshotId());
                    cp.lastAttemptedSnapshotId(meta.snapshotId());
                    try {
                        transactions.executeWithoutResult(status -> {
                            coordinator.heartbeat(attempt);
                            snapshotCatalog.saveIfAbsent(meta);
                            if (!cpRepo.saveOwned(cp, runId)) {
                                throw new ConcurrentExtractionException("checkpoint ownership lost");
                            }
                            runRepo.update(run);
                        });
                    } catch (RuntimeException failure) {
                        // A failed reference transaction must not leak temporary pointers to the failure path.
                        run.snapshotId(oldRunSnapshot);
                        cp.lastAttemptedSnapshotId(oldAttempted);
                        throw failure;
                    }
                }
                log.info(
                        "run {}: snapshot ready id={} resources={} relations={}",
                        runId,
                        meta.snapshotId(),
                        meta.resourceCount(),
                        meta.relationCount());
            }

            if (extract) {
                run.transitionTo(ExtractionStatus.SNAPSHOT_READY);
            }
            updateOwned(run,attempt);

            run.transitionTo(ExtractionStatus.DIFFING);
            updateOwned(run,attempt);

            ChangeDetector.Stats stats;
            boolean previousAvailable=run.previousSnapshotId()==null || store.exists(run.previousSnapshotId());
            if(!previousAvailable)throw new EdaException("committed baseline missing; explicit reconciliation required");
            if(coordinator.pending(attempt).manifestDigest()!=null){
                // READY_DIFF survives retry: count and replay the exact durable ordered audit.
                stats=coordinator.countChanges(runId);
            }else{
                transactions.executeWithoutResult(status->{
                    coordinator.heartbeat(attempt);
                    changeRepo.deleteByRunId(runId); // remove incomplete, unpublished change set only
                });
                var writer=new ChangeBatchWriter(maxStageRows,maxStageBytes,maxStageBatches,batch->transactions.executeWithoutResult(status->{
                    coordinator.heartbeat(attempt);
                    changeRepo.saveAll(runId,resolveSourceSystem(run.dataSourceId()),run.dataSourceId(),batch);
                }));
                try(var prev=run.previousSnapshotId()==null?null:store.openResources(run.previousSnapshotId());
                    var curr=store.openResources(run.snapshotId())){
                    stats=detector.detect(prev==null?Collections.emptyIterator():prev,curr,writer);
                    writer.flush();
                }
            }
            run.transitionTo(ExtractionStatus.DELIVERING);
            updateOwned(run,attempt);
            // Receiver reads stable phase/id pages; only the immutable digest manifest is retained.
            var receipt=coordinator.deliver(attempt,run.snapshotId(),run.previousSnapshotId());

            run.recordStats(stats.created(), stats.updated(), stats.deleted());
            run.transitionTo(ExtractionStatus.SUCCEEDED);
            cp.lastSuccessSnapshotId(run.snapshotId());
            cp.lastAttemptedSnapshotId(run.snapshotId());
            cp.status("IDLE");
            cp.errorMessage(null);
            transactions.executeWithoutResult(status -> {
                if (coordinator.confirm(attempt,receipt)!=JdbcLaneCoordinator.Confirmation.NEWLY_CONFIRMED) {
                    throw new ConcurrentExtractionException("receipt already confirmed");
                }
                if (!cpRepo.saveOwned(cp, runId)) {
                    throw new ConcurrentExtractionException("checkpoint ownership lost");
                }
                runRepo.update(run);
            });
            return run;
        } catch (RuntimeException e) {
            run.fail("FIXTURE_EXECUTION_FAILED");
            cp.status("IDLE");
            cp.errorMessage("FIXTURE_EXECUTION_FAILED");
            // Restore the pinned successful baseline; a failed attempt cannot advance it.
            cp.lastSuccessSnapshotId(committedBaseline);
            transactions.executeWithoutResult(status -> {
                coordinator.heartbeat(attempt);
                if (e instanceof ChangeBatchWriter.QuotaExceeded && coordinator.pending(attempt).manifestDigest()==null) {
                    // Recover space from incomplete unpublished diff, never discard a READY_DIFF.
                    changeRepo.deleteByRunId(runId);
                }
                if (!cpRepo.saveOwned(cp, runId)) {
                    throw new ConcurrentExtractionException("checkpoint ownership lost");
                }
                runRepo.update(run);
                coordinator.release(attempt);
            });
            log.warn("run {} failed; error type {}", runId, e.getClass().getSimpleName());
            return run;
        } finally {
            renewal.cancel(false);
        }
    }

    /**
     * Lane lock and epoch validation are held in the SAME transaction as checkpoint ownership.
     * Initialization is an independent, harmless IDLE insert outside this transaction.
     */
    ExtractionCheckpoint claimFencedCheckpoint(JdbcLaneCoordinator.Attempt attempt,String source,String scope,
                                                 AccessMode mode,long runId) {
        cpRepo.ensureExists(source,scope,mode);
        return transactions.execute(status->{
            coordinator.heartbeat(attempt); // acquires row lock and joins this transaction
            ExtractionRun current=runRepo.findById(runId).orElseThrow(()->new ConcurrentExtractionException("run not found"));
            if(current.status()==ExtractionStatus.SUCCEEDED || current.status()==ExtractionStatus.CANCELLED)
                throw new ConcurrentExtractionException("terminal run cannot claim checkpoint");
            return cpRepo.claimExisting(source,scope,mode,runId)
                    .or(()->cpRepo.adoptRunning(source,scope,mode,runId))
                    .orElseThrow(()->new ConcurrentExtractionException("checkpoint belongs to a different run"));
        });
    }

    private void releaseQuietly(JdbcLaneCoordinator.Attempt attempt,RuntimeException original) {
        try {coordinator.release(attempt);}
        catch(RuntimeException stale) {original.addSuppressed(stale);}
    }

    private void updateOwned(ExtractionRun run,JdbcLaneCoordinator.Attempt a) {
        transactions.executeWithoutResult(status -> {
            coordinator.heartbeat(a);
            runRepo.update(run);
        });
    }

    private Path extractAndRetrieve(ExtractionRun run, ExtractionRequest request, long runId, JdbcLaneCoordinator.Attempt attempt) {
        DataSourceConnector connector = connectors.require(run.dataSourceId());
        ExtractionRequest req =
                new ExtractionRequest(
                        run.dataSourceId(), request.scope(), run.extractionType(), run.triggerType(), request.dropBundleRef());
        coordinator.heartbeat(attempt);
        ExtractionTask task = connector.startExtraction(req, runId);
        long startNanos = System.nanoTime();
        while (!task.status().isTerminal()) {
            if (System.nanoTime() - startNanos >= EXTRACTION_TIMEOUT_NANOS) {
                connector.cancel(task);
                throw new EdaException("connector polling timed out");
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                connector.cancel(task);
                throw new EdaException("extraction interrupted", e);
            }
            coordinator.heartbeat(attempt);
            task = connector.getStatus(task);
        }
        if (task.status() != ExtractionTaskStatus.SNAPSHOT_READY) {
            throw new EdaException(
                    "connector task ended with "
                            + task.status()
                            + (task.errorMessage() != null ? ": " + task.errorMessage() : ""));
        }
        return connector.retrieve(task);
    }
}
