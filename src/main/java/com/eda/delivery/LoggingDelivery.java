package com.eda.delivery;

import com.eda.domain.model.ExternalChange;
import com.eda.domain.model.ExtractionRun;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/** Default no-op delivery implementation that logs change summaries. */
public class LoggingDelivery implements DeliveryPort {

    private static final Logger log = LoggerFactory.getLogger(LoggingDelivery.class);

    @Override
    public void deliver(ExtractionRun run, List<ExternalChange> changes) {
        log.info(
                "[delivery] run={} ds={} scope={} snapshot={} changes={}",
                run.id(),
                run.dataSourceId(),
                run.scopeKey(),
                run.snapshotId(),
                changes.size());
    }
}
