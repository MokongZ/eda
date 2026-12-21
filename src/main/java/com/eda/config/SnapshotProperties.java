package com.eda.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "eda.snapshot")
public record SnapshotProperties(String storeDir, int retentionDays, String dropDir) {

    public SnapshotProperties {
        if (storeDir == null || storeDir.isBlank()) {
            storeDir = System.getProperty("user.dir") + "/snapshots";
        }
        if (retentionDays <= 0) {
            retentionDays = 7;
        }
        if (dropDir == null || dropDir.isBlank()) {
            dropDir = System.getProperty("user.dir") + "/drop";
        }
    }
}
