package com.eda.diff;

import com.eda.domain.model.ExternalChange;
import com.eda.domain.model.ExternalResource;

import java.util.Iterator;
import java.util.function.Consumer;

public interface ChangeDetector {

    Stats detect(
            Iterator<ExternalResource> previous,
            Iterator<ExternalResource> current,
            Consumer<ExternalChange> sink);

    record Stats(long created, long updated, long deleted) {
        public static final Stats ZERO = new Stats(0, 0, 0);
    }
}
