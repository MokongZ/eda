package com.eda.config;

import com.eda.product.*;
import com.eda.platform.*;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty(prefix="eda.platform-v2",name={"enabled","managed-registry"},havingValue="true")
@EnableConfigurationProperties(PlatformRegistryProperties.class)
public class PlatformRegistryConfig {
    @Bean
    public ManagedPlatformRegistry managedPlatformRegistry(DataSource dataSource,PlatformRegistryProperties props,
            @org.springframework.beans.factory.annotation.Value("${eda.platform-v2.mapping-management:false}") boolean mappingManaged){
        var profiles=new ConnectorProfiles(props.profiles(),props.profileGrants(),System::getenv);
        var registry=new ManagedPlatformRegistry(dataSource,profiles,mappingManaged);
        registry.catalog(); // validates explicit marker, immutable descriptors and no unmanaged routes; no external IO
        return registry;
    }
    @Bean
    public PlatformRunProvider platformRunProvider(ManagedPlatformRegistry registry,JdbcPlatformLedger ledger){
        return (principal,selection,sequence) -> new PlatformRunServiceV2(
                registry.catalogForRoute(principal,selection,sequence),ledger);
    }
}
