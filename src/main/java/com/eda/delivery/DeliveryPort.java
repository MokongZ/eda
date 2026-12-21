package com.eda.delivery;

import com.eda.domain.model.ExternalChange;
import com.eda.domain.model.ExtractionRun;

import java.util.List;

/** Downstream delivery SPI (webhook, message bus, REST sink, etc.). */
public interface DeliveryPort {

    void deliver(ExtractionRun run, List<ExternalChange> changes);
}
