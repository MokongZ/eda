package com.eda.domain.enums;

/** How a connector accesses its external data source (used to isolate checkpoints). */
public enum AccessMode {
    API,
    BATCH,
    DROP,
    CUSTOM
}
