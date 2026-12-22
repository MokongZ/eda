package com.eda.service;

import com.eda.config.SnapshotProperties;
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

@SpringBootTest
@ActiveProfiles("test")
class ExtractionServiceTest {

    @Autowired private ExtractionService extractionService;
    @Autowired private SnapshotMaintenanceService maintenanceService;
    @Autowired private SnapshotProperties snapshotProperties;

    private static ExternalResource res(String container, String id, String body) {
        return new ExternalResource(
                container, id, "Requirement", id, body, null, false, null, null, Map.of(), List.of());
    }

    @Test
    void fullThenIncrementalDiffThenRebaselineAfterDelete() throws Exception {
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

        // 3. Delete snapshot2 -> unbinds checkpoint -> next run acts as fresh FULL baseline
        maintenanceService.delete(run2.snapshotId());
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
        assertEquals(ExtractionType.FULL, run3.extractionType());
        assertEquals(1, run3.recordsCreated());
    }

    @Test
    void excessiveDeletionCannotPublishOrAdvanceBaseline() throws Exception {
        String scope = "guard-" + UUID.randomUUID();
        Path dir = Path.of(snapshotProperties.dropDir(), "snapshot_" + scope);
        var request = new ExtractionRequest(LocalDropConnector.DEFAULT_DATA_SOURCE_ID,
                new ExtractionScope(scope), ExtractionType.INCREMENTAL, TriggerType.MANUAL);
        var rows = List.of(res("c", "1", "x"), res("c", "2", "x"), res("c", "3", "x"));
        SnapshotRawWriter.write(dir, scope + "-a", scope, rows, 10);
        var baseline = extractionService.execute(request);
        assertEquals(ExtractionStatus.SUCCEEDED, baseline.status());
        SnapshotRawWriter.write(dir, scope + "-b", scope, rows.subList(0, 1), 10);
        var blocked = extractionService.execute(request);
        assertEquals(ExtractionStatus.FAILED, blocked.status());
        assertEquals(List.of(), extractionService.changesOf(blocked.id()));
        SnapshotRawWriter.write(dir, scope + "-c", scope, rows.subList(0, 2), 10);
        var recovered = extractionService.execute(request);
        assertEquals(ExtractionStatus.SUCCEEDED, recovered.status());
        assertEquals(baseline.snapshotId(), recovered.previousSnapshotId());
        assertEquals(1, recovered.recordsDeleted());
    }
}
