package com.eda.mvp;

import com.eda.config.MvpProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix = "eda.mvp", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(MvpProperties.class)
public class MvpConfig {
    @Bean
    public EndpointGuard endpointGuard(MvpProperties props,
                                       @Value("${eda.fixture-mode:false}") boolean fixtureMode) {
        return new EndpointGuard(props, fixtureMode, System::getenv);
    }
}
