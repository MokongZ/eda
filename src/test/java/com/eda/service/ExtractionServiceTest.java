package com.eda.service;

import com.eda.config.SnapshotProperties;
import com.eda.exception.ConcurrentExtractionException;
import com.eda.connector.drop.LocalDropConnector;
import com.eda.domain.enums.ExtractionStatus;
import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.ExternalChange;
import com.eda.domain.model.ExternalResource;
import com.eda.domain.model.ExtractionRequest;
import com.eda.domain.model.ExtractionRun;
import com.eda.domain.model.ExtractionScope;
import com.eda.store.SnapshotRawWriter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest
@ActiveProfiles("test")
class ExtractionServiceTest {

    @Autowired private ExtractionService extractionService;
    @Autowired private SnapshotMaintenanceService maintenanceService;
    @Autowired private SnapshotProperties snapshotProperties;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;

    private static ExternalResource res(String container, String id, String body) {
        return new ExternalResource(
                container, id, "Requirement", id, body, null, false, null, null, Map.of(), List.of());
    }

    @Test
    void fullThenIncrementalDiffRetainsSuccessfulBaseline() throws Exception {
        String scope = "SCOPE-" + UUID.randomUUID().toString().substring(0, 8);
        Path dropDir = Path.of(snapshotProperties.dropDir()).toAbsolutePath();

        // 1. First run requested as INCREMENTAL without baseline -> downgrades to FULL
        Path snap1 = dropDir.resolve("snapshot_" + scope + "_1");
        SnapshotRawWriter.write(
                snap1, "b1-" + scope, scope, List.of(res("m1", "R1", "v1"), res("m1", "R2", "v1")), 10);

        ExtractionRun run1 =
                extractionService.execute(
                        new ExtractionRequest(
                                LocalDropConnector.DEFAULT_DATA_SOURCE_ID,
                                new ExtractionScope(scope),
                                ExtractionType.INCREMENTAL,
                                TriggerType.MANUAL));

        assertEquals(ExtractionStatus.SUCCEEDED, run1.status());
        assertEquals(ExtractionType.FULL, run1.extractionType());
        assertEquals(2, run1.recordsCreated());
        assertEquals(0, run1.recordsUpdated());
        assertEquals(0, run1.recordsDeleted());
        assertNotNull(run1.snapshotId());

        // 2. Second run: R1 updated, R2 deleted, R3 created
        Thread.sleep(20); // ensure newer mtime for dropDir scan
        Path snap2 = dropDir.resolve("snapshot_" + scope + "_2");
        SnapshotRawWriter.write(
                snap2, "b2-" + scope, scope, List.of(res("m1", "R1", "v2"), res("m1", "R3", "new")), 10);

        ExtractionRun run2 =
                extractionService.execute(
                        new ExtractionRequest(
                                LocalDropConnector.DEFAULT_DATA_SOURCE_ID,
                                new ExtractionScope(scope),
                                ExtractionType.INCREMENTAL,
                                TriggerType.MANUAL));

        assertEquals(ExtractionStatus.SUCCEEDED, run2.status());
        assertEquals(ExtractionType.INCREMENTAL, run2.extractionType());
        assertEquals(1, run2.recordsCreated());
        assertEquals(1, run2.recordsUpdated());
        assertEquals(1, run2.recordsDeleted());

        List<ExternalChange> changes = extractionService.changesOf(run2.id());
        assertEquals(3, changes.size());

        // 3. Successful baseline is protected from deletion.
        assertThrows(ConcurrentExtractionException.class, () -> maintenanceService.delete(run2.snapshotId()));
        Thread.sleep(20);
        Path snap3 = dropDir.resolve("snapshot_" + scope + "_3");
        SnapshotRawWriter.write(
                snap3, "b3-" + scope, scope, List.of(res("m1", "R1", "v2")), 10);

        ExtractionRun run3 =
                extractionService.execute(
                        new ExtractionRequest(
                                LocalDropConnector.DEFAULT_DATA_SOURCE_ID,
                                new ExtractionScope(scope),
                                ExtractionType.INCREMENTAL,
                                TriggerType.MANUAL));

        assertEquals(ExtractionStatus.SUCCEEDED, run3.status());
        assertEquals(ExtractionType.INCREMENTAL, run3.extractionType());
        assertEquals(0, run3.recordsCreated());
        assertEquals(1, run3.recordsDeleted());
        var lane = new JdbcLaneCoordinator.LaneKey(LocalDropConnector.DEFAULT_DATA_SOURCE_ID,scope,"offline-fixture-v1");
        assertEquals(3L,jdbc.queryForObject("SELECT last_consumed_sequence FROM eda_lane_state WHERE lane_id=?",Long.class,lane.id()));
        assertEquals(3L,jdbc.queryForObject("SELECT baseline_sequence FROM fixture_receiver_lane WHERE lane_id=?",Long.class,lane.id()));
        assertEquals(3L,jdbc.queryForObject("SELECT COUNT(*) FROM eda_delivery_terminal WHERE lane_id=?",Long.class,lane.id()));
    }

    @Test
    void missingSnapshotCanBeAbortedWithoutAdvancingBaseline() {
        String scope="MISSING-"+UUID.randomUUID();
        var request=new ExtractionRequest(LocalDropConnector.DEFAULT_DATA_SOURCE_ID,new ExtractionScope(scope),ExtractionType.FULL,TriggerType.MANUAL);
        var failed=extractionService.execute(request);
        assertEquals(ExtractionStatus.FAILED,failed.status());
        var aborted=extractionService.abortFailed(failed.id());
        assertEquals(ExtractionStatus.CANCELLED,aborted.status());
        var lane=new JdbcLaneCoordinator.LaneKey(LocalDropConnector.DEFAULT_DATA_SOURCE_ID,scope,"offline-fixture-v1");
        assertEquals(1L,jdbc.queryForObject("SELECT last_consumed_sequence FROM eda_lane_state WHERE lane_id=?",Long.class,lane.id()));
        assertEquals(0L,jdbc.queryForObject("SELECT last_baseline_sequence FROM eda_lane_state WHERE lane_id=?",Long.class,lane.id()));
        Path raw=Path.of(snapshotProperties.dropDir()).toAbsolutePath().resolve("snapshot_"+scope);
        SnapshotRawWriter.write(raw,"later",scope,List.of(res("m","R","new")),10);
        var later=extractionService.execute(request);
        assertEquals(ExtractionStatus.SUCCEEDED,later.status());
        assertEquals(1,later.recordsCreated());
        assertEquals(2L,jdbc.queryForObject("SELECT last_baseline_sequence FROM eda_lane_state WHERE lane_id=?",Long.class,lane.id()));
    }
}
