package com.eda.connector;

import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.ExtractionRequest;
import com.eda.domain.model.ExtractionTask;

import java.nio.file.Path;

/**
 * SPI for external engineering data source connectors.
 *
 * <p>A connector is solely responsible for producing a standard snapshot directory
 * ({@code metadata.json} + {@code part_*.json} containing {@link com.eda.domain.model.ExternalResource}
 * lists). Snapshot storage, content hashing, diffing, checkpointing, and delivery are handled by EDA.
 */
public interface DataSourceConnector {

    /** Unique instance id registered in {@link DataSourceConnectorRegistry}, e.g. {@code jira-prod}. */
    String dataSourceId();

    /** Logical source system type recorded in change audits, e.g. {@code doors}, {@code polarion}, {@code drop}. */
    String sourceSystem();

    /** Access mode used to isolate checkpoints for the same data source. */
    AccessMode accessMode();

    /** Start an extraction task (may complete immediately or asynchronously). */
    ExtractionTask startExtraction(ExtractionRequest request, long runId);

    /** Poll task status until terminal ({@code SNAPSHOT_READY} / {@code FAILED} / {@code CANCELLED}). */
    ExtractionTask getStatus(ExtractionTask task);

    /** Retrieve the raw snapshot directory produced by a ready task. */
    Path retrieve(ExtractionTask task);

    /** Cancel an in-flight extraction and release external resources. */
    void cancel(ExtractionTask task);
}
