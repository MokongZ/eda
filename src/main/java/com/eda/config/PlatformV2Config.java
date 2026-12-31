package com.eda.config;

import com.eda.platform.JdbcPlatformLedger;
import com.eda.platform.PlatformPlanningV2.Catalog;
import com.eda.platform.PlatformRunServiceV2;
import com.eda.platform.PlatformRunProvider;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Explicit opt-in reference application path, PostgreSQL only. A trusted
 * deployment must provide a server-owned Catalog bean with validated immutable
 * registrations. Never creates a catalog from arbitrary client endpoints.
 */
@Configuration
@ConditionalOnProperty(prefix="eda.platform-v2",name="enabled",havingValue="true")
public class PlatformV2Config {
    @Bean
    public JdbcPlatformLedger platformLedger(DataSource dataSource,ApiSecurityProperties security,
            org.springframework.core.env.Environment env){
        if(security.allowTestFixture())throw new IllegalArgumentException("P6 requires real configured authentication");
        var retention=org.springframework.boot.context.properties.bind.Binder.get(env)
                .bind("eda.platform-v2.retention",JdbcPlatformLedger.Retention.class)
                .orElseGet(JdbcPlatformLedger.Retention::defaults);
        JdbcPlatformLedger ledger=new JdbcPlatformLedger(dataSource,retention);
        ledger.requireP6(); // fail closed if real migrated PostgreSQL unavailable
        return ledger;
    }
    @Bean
    @ConditionalOnProperty(prefix="eda.platform-v2",name="managed-registry",havingValue="false",matchIfMissing=true)
    public PlatformRunServiceV2 platformRunService(Catalog catalog,JdbcPlatformLedger ledger){
        ledger.requireStaticMode();
        var bindings=catalog.currentBindings();
        if(bindings.isEmpty())throw new IllegalArgumentException("at least one configured reference route required");
        bindings.forEach(binding->{
            if("offline-fixture-v1".equals(binding.route().targetId()))
                throw new IllegalArgumentException("legacy fixture target ID reserved");
            ledger.validateBinding(binding);
        });
        return new PlatformRunServiceV2(catalog,ledger);
    }
    @Bean
    @ConditionalOnProperty(prefix="eda.platform-v2",name="managed-registry",havingValue="false",matchIfMissing=true)
    public PlatformRunProvider platformRunProvider(PlatformRunServiceV2 service){return (principal,selection,sequence)->service;}
}
