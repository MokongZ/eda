package com.eda.connector.drop;

import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.ExternalResource;
import com.eda.domain.model.ExtractionRequest;
import com.eda.domain.model.ExtractionScope;
import com.eda.exception.EdaException;
import com.eda.store.SnapshotRawWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LocalDropConnectorTest {
    @TempDir Path drop;

    @Test
    void boundUploadCannotBeReplacedByNewerSameScope() throws Exception {
        String first = "snapshot_upload_" + "1".repeat(32);
        String second = "snapshot_upload_" + "2".repeat(32);
        Path a = drop.resolve(first);
        Path b = drop.resolve(second);
        var resource = new ExternalResource("c", "1", "Requirement", "test", "body", null, false,
                null, null, Map.of(), List.of());
        SnapshotRawWriter.write(a, "a", "A", List.of(resource), 1);
        SnapshotRawWriter.write(b, "b", "A", List.of(resource), 1);
        Files.setLastModifiedTime(a, FileTime.fromMillis(1000));
        Files.setLastModifiedTime(b, FileTime.fromMillis(2000));
        LocalDropConnector connector = new LocalDropConnector("drop", drop);
        ExtractionRequest request = new ExtractionRequest("drop", new ExtractionScope("A"),
                ExtractionType.FULL, TriggerType.DROP, first);
        assertEquals(a.toAbsolutePath(), connector.retrieve(connector.startExtraction(request, 1)));
        ExtractionRequest wrongScope = new ExtractionRequest("drop", new ExtractionScope("B"),
                ExtractionType.FULL, TriggerType.DROP, first);
        assertThrows(EdaException.class, () -> connector.startExtraction(wrongScope, 2));
        ExtractionRequest missing = new ExtractionRequest("drop", new ExtractionScope("A"),
                ExtractionType.FULL, TriggerType.DROP, "snapshot_upload_" + "3".repeat(32));
        assertThrows(EdaException.class, () -> connector.startExtraction(missing, 3));
    }
}
