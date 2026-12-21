package com.eda.config;

import com.eda.connector.drop.LocalDropConnector;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "eda.drop")
public record DropProperties(Boolean autoExtract, String dataSourceId) {

    public DropProperties {
        if (autoExtract == null) {
            autoExtract = Boolean.TRUE;
        }
        if (dataSourceId == null || dataSourceId.isBlank()) {
            dataSourceId = LocalDropConnector.DEFAULT_DATA_SOURCE_ID;
        }
    }
}
