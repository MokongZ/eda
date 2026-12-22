package com.eda.service;

import com.eda.connector.DataSourceConnector;
import com.eda.connector.DataSourceConnectorRegistry;
import com.eda.delivery.DeliveryPort;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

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

    private final DataSourceConnectorRegistry connectors;
    private final SnapshotStore store;
    private final ChangeDetector detector;
    private final double maxDeleteRatio;
    private final DeliveryPort delivery;
    private final RunRepository runRepo;
    private final CheckpointRepository cpRepo;
    private final ChangeRepository changeRepo;
    private final SnapshotCatalogRepository snapshotCatalog;
    private final ExecutorService executor = Executors.newFixedThreadPool(2);

    public ExtractionService(
            DataSourceConnectorRegistry connectors,
            SnapshotStore store,
            ChangeDetector detector,
            DeliveryPort delivery,
            RunRepository runRepo,
            CheckpointRepository cpRepo,
            ChangeRepository changeRepo,
            SnapshotCatalogRepository snapshotCatalog,
            @Value("${eda.snapshot.max-delete-ratio:0.5}") double maxDeleteRatio) {
        if (!(maxDeleteRatio >= 0 && maxDeleteRatio <= 1)) {
            throw new IllegalArgumentException("eda.snapshot.max-delete-ratio must be between 0 and 1");
        }
        this.maxDeleteRatio = maxDeleteRatio;
        this.connectors = connectors;
        this.store = store;
        this.detector = detector;
        this.delivery = delivery;
        this.runRepo = runRepo;
        this.cpRepo = cpRepo;
        this.changeRepo = changeRepo;
        this.snapshotCatalog = snapshotCatalog;
    }

    public long submit(ExtractionRequest request) {
        ExtractionRun run = newRun(request);
        runRepo.insert(run);
        executor.submit(() -> runExisting(run.id(), request.scope(), true));
        return run.id();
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
        ExtractionRun run = newRun(request);
        runRepo.insert(run);
        return runExisting(run.id(), request.scope(), true);
    }

    public ExtractionRun replay(long runId) {
        ExtractionRun run =
                runRepo.findById(runId)
                        .orElseThrow(() -> new EdaException("run not found: " + runId));
        if (run.status() != ExtractionStatus.FAILED && run.status() != ExtractionStatus.CANCELLED) {
            throw new EdaException(
                    "replay only allowed for FAILED/CANCELLED run, current=" + run.status());
        }
        if (run.snapshotId() == null) {
            throw new EdaException("run has no snapshot to replay: " + runId);
        }
        return runExisting(runId, new ExtractionScope(run.scopeKey()), false);
    }

    public ExtractionRun getRun(long runId) {
        return runRepo.findById(runId).orElse(null);
    }

    public List<ExtractionRun> recent(int limit) {
        return runRepo.recent(limit);
    }

    public List<ExternalChange> changesOf(long runId) {
        return changeRepo.findByRunId(runId);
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

    private ExtractionRun runExisting(long runId, ExtractionScope scope, boolean extract) {
        ExtractionRun run =
                runRepo.findById(runId)
                        .orElseThrow(() -> new EdaException("run not found: " + runId));
        AccessMode mode = resolveAccessMode(run.dataSourceId());
        ExtractionCheckpoint cp =
                cpRepo.findBy(run.dataSourceId(), run.scopeKey(), mode)
                        .orElseGet(() -> new ExtractionCheckpoint(run.dataSourceId(), run.scopeKey(), mode));

        if (cp.isRunning() && run.status() == ExtractionStatus.REQUESTED) {
            run.fail("concurrent run in progress for scope " + run.scopeKey());
            runRepo.update(run);
            throw new ConcurrentExtractionException("scope already running: " + run.scopeKey());
        }
        cp.status("RUNNING");
        cp.lastRunId(runId);
        cp.errorMessage(null);
        cpRepo.save(cp);

        try {
            if (extract) {
                run.transitionTo(ExtractionStatus.EXTRACTING);
                runRepo.update(run);
                Path rawDir = extractAndRetrieve(run, scope, runId);
                SnapshotMeta meta = store.ingest(rawDir, runId, run.dataSourceId(), run.scopeKey());
                run.snapshotId(meta.snapshotId());
                cp.lastAttemptedSnapshotId(meta.snapshotId());
                snapshotCatalog.saveIfAbsent(meta);
                log.info(
                        "run {}: snapshot ready id={} resources={} relations={}",
                        runId,
                        meta.snapshotId(),
                        meta.resourceCount(),
                        meta.relationCount());
            }

            run.transitionTo(ExtractionStatus.SNAPSHOT_READY);
            cp = cpRepo.findBy(run.dataSourceId(), run.scopeKey(), mode).orElse(cp);
            run.previousSnapshotId(cp.lastSuccessSnapshotId());
            runRepo.update(run);

            run.transitionTo(ExtractionStatus.DIFFING);
            runRepo.update(run);

            List<ExternalChange> changes = new ArrayList<>();
            ChangeDetector.Stats stats;
            boolean previousAvailable =
                    run.previousSnapshotId() == null || store.exists(run.previousSnapshotId());
            if (!previousAvailable) {
                log.warn(
                        "run {}: previous snapshot {} missing for scope {} -> re-baselining with 0 changes",
                        runId,
                        run.previousSnapshotId(),
                        run.scopeKey());
                stats = ChangeDetector.Stats.ZERO;
            } else {
                Iterator<com.eda.domain.model.ExternalResource> prevIter =
                        run.previousSnapshotId() == null
                                ? Collections.emptyIterator()
                                : store.resources(run.previousSnapshotId());
                Iterator<com.eda.domain.model.ExternalResource> currIter =
                        store.resources(run.snapshotId());
                stats = detector.detect(prevIter, currIter, changes::add);
                if (stats.deleted() > 0) {
                    store.validateDeletions(run.previousSnapshotId(), run.snapshotId(), stats.deleted(), maxDeleteRatio);
                }
            }

            run.transitionTo(ExtractionStatus.DELIVERING);
            runRepo.update(run);

            if (!changes.isEmpty()) {
                changeRepo.saveAll(
                        runId, resolveSourceSystem(run.dataSourceId()), run.dataSourceId(), changes);
            }
            delivery.deliver(run, changes);

            run.recordStats(stats.created(), stats.updated(), stats.deleted());
            run.transitionTo(ExtractionStatus.SUCCEEDED);
            runRepo.update(run);

            cp.lastSuccessSnapshotId(run.snapshotId());
            cp.lastAttemptedSnapshotId(run.snapshotId());
            cp.status("IDLE");
            cp.errorMessage(null);
            cpRepo.save(cp);
            return run;
        } catch (RuntimeException e) {
            run.fail(e.getMessage());
            runRepo.update(run);
            cp.status("IDLE");
            cp.errorMessage(e.getMessage());
            cpRepo.save(cp);
            log.warn("run {} failed: {}", runId, e.getMessage());
            return run;
        }
    }

    private Path extractAndRetrieve(ExtractionRun run, ExtractionScope scope, long runId) {
        DataSourceConnector connector = connectors.require(run.dataSourceId());
        ExtractionRequest req =
                new ExtractionRequest(
                        run.dataSourceId(), scope, run.extractionType(), TriggerType.MANUAL);
        ExtractionTask task = connector.startExtraction(req, runId);
        while (!task.status().isTerminal()) {
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                connector.cancel(task);
                throw new EdaException("extraction interrupted", e);
            }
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
