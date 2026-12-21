package com.eda.config;

import com.eda.connector.drop.LocalDropConnector;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "eda.schedule")
public record ScheduleProperties(
        boolean enabled,
        Duration fixedDelay,
        Duration initialDelay,
        String dataSourceId,
        String scope) {

    public ScheduleProperties {
        if (fixedDelay == null || fixedDelay.isNegative() || fixedDelay.isZero()) {
            fixedDelay = Duration.ofMinutes(30);
        }
        if (initialDelay == null || initialDelay.isNegative()) {
            initialDelay = Duration.ofMinutes(1);
        }
        if (dataSourceId == null || dataSourceId.isBlank()) {
            dataSourceId = LocalDropConnector.DEFAULT_DATA_SOURCE_ID;
        }
        if (scope == null || scope.isBlank()) {
            scope = "DEFAULT";
        }
    }
}
