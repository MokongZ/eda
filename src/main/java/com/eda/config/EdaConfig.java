package com.eda.config;

import com.eda.connector.DataSourceConnector;
import com.eda.connector.DataSourceConnectorRegistry;
import com.eda.connector.drop.LocalDropConnector;
import com.eda.delivery.DeliveryPort;
import com.eda.delivery.LoggingDelivery;
import com.eda.diff.ChangeDetector;
import com.eda.diff.SnapshotDiffDetector;
import com.eda.store.LocalSnapshotStore;
import com.eda.store.SnapshotStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.util.List;

/** Core EDA bean wiring. Custom connectors/delivery ports are auto-discovered as Spring beans. */
@Configuration
@org.springframework.scheduling.annotation.EnableScheduling
@EnableConfigurationProperties({
    SnapshotProperties.class,
    DropProperties.class,
    ScheduleProperties.class,
    ApiSecurityProperties.class
})
public class EdaConfig {

    @Bean
    @ConditionalOnMissingBean
    public SnapshotStore snapshotStore(SnapshotProperties props) {
        return new LocalSnapshotStore(Path.of(props.storeDir()));
    }

    @Bean
    @ConditionalOnMissingBean
    public ChangeDetector changeDetector() {
        return new SnapshotDiffDetector();
    }

    @Bean
    @ConditionalOnMissingBean
    public DeliveryPort deliveryPort() {
        return new LoggingDelivery();
    }

    @Bean
    public DataSourceConnector localDropConnector(
            SnapshotProperties snapshotProps, DropProperties dropProps) {
        return new LocalDropConnector(
                dropProps.dataSourceId(), Path.of(snapshotProps.dropDir()).toAbsolutePath());
    }

    @Bean
    public DataSourceConnectorRegistry connectorRegistry(List<DataSourceConnector> connectors) {
        return new DataSourceConnectorRegistry(connectors);
    }
}
