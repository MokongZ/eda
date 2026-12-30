package com.eda.service;

import com.eda.config.SnapshotProperties;
import com.eda.connector.drop.LocalDropConnector;
import com.eda.domain.enums.AccessMode;
import com.eda.domain.enums.ExtractionStatus;
import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.ExternalResource;
import com.eda.domain.model.ExtractionRequest;
import com.eda.domain.model.ExtractionScope;
import com.eda.persistence.CheckpointRepository;
import com.eda.store.SnapshotRawWriter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"eda.change-stage.max-rows=501","eda.fixture-queue-auto=false",
        "spring.datasource.url=jdbc:h2:mem:edaquota;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
        "eda.snapshot.store-dir=target/quota-work/snapshots","eda.snapshot.drop-dir=target/quota-work/drop"})
@ActiveProfiles("test")
class ChangeStageQuotaTest {
    @Autowired ExtractionService service;
    @Autowired CheckpointRepository checkpoints;
    @Autowired SnapshotProperties props;

    @Test
    void overrunAfterFirstPersistedBatchClearsUnarmedRowsAndPreservesBaseline() {
        String scope="quota-"+UUID.randomUUID();
        var resources=new ArrayList<ExternalResource>();
        for(int i=0;i<502;i++)resources.add(new ExternalResource("c","id"+i,"R","title","data",null,false,null,null,Map.of(),List.of()));
        Path raw=Path.of(props.dropDir()).resolve("snapshot_"+scope);
        SnapshotRawWriter.write(raw,"quota",scope,resources,100);
        var request=new ExtractionRequest(LocalDropConnector.DEFAULT_DATA_SOURCE_ID,new ExtractionScope(scope),ExtractionType.FULL,TriggerType.MANUAL);
        var run=service.execute(request);
        assertEquals(ExtractionStatus.FAILED,run.status());
        assertTrue(service.changesOf(run.id()).isEmpty());
        var cp=checkpoints.findBy(request.dataSourceId(),scope,AccessMode.DROP).orElseThrow();
        assertNull(cp.lastSuccessSnapshotId());
        assertEquals(ExtractionStatus.CANCELLED,service.abortFailed(run.id()).status());
    }
    @Test
    void quotaFailureDoesNotReplaceExistingSuccessfulBaseline() throws Exception {
        String scope="quota-baseline-"+UUID.randomUUID();
        Path first=Path.of(props.dropDir()).resolve("snapshot_"+scope+"_a");
        var original=new ExternalResource("c","id","R","title","data",null,false,null,null,Map.of(),List.of());
        SnapshotRawWriter.write(first,"first",scope,List.of(original),10);
        var request=new ExtractionRequest(LocalDropConnector.DEFAULT_DATA_SOURCE_ID,new ExtractionScope(scope),ExtractionType.FULL,TriggerType.MANUAL);
        var initial=service.execute(request);
        assertEquals(ExtractionStatus.SUCCEEDED,initial.status());
        var second=Path.of(props.dropDir()).resolve("snapshot_"+scope+"_b");
        var larger=new ArrayList<ExternalResource>();larger.add(original);
        for(int i=0;i<502;i++)larger.add(new ExternalResource("c","new"+i,"R","title","data",null,false,null,null,Map.of(),List.of()));
        SnapshotRawWriter.write(second,"second",scope,larger,100);
        java.nio.file.Files.setLastModifiedTime(first,java.nio.file.attribute.FileTime.fromMillis(1000));
        java.nio.file.Files.setLastModifiedTime(second,java.nio.file.attribute.FileTime.fromMillis(2000));
        var failed=service.execute(request);
        assertEquals(ExtractionStatus.FAILED,failed.status());
        assertEquals(initial.snapshotId(),checkpoints.findBy(request.dataSourceId(),scope,AccessMode.DROP).orElseThrow().lastSuccessSnapshotId());
        assertTrue(service.changesOf(failed.id()).isEmpty());
        assertEquals(ExtractionStatus.CANCELLED,service.abortFailed(failed.id()).status());
        assertEquals(initial.snapshotId(),checkpoints.findBy(request.dataSourceId(),scope,AccessMode.DROP).orElseThrow().lastSuccessSnapshotId());
    }
}
