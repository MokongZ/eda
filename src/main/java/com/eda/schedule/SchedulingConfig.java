package com.eda.schedule;

import com.eda.config.ScheduleProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.IntervalTask;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/** Programmatic fixed-delay scheduler bound cleanly to Spring Boot {@link java.time.Duration}. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "eda.schedule.enabled", havingValue = "true")
public class SchedulingConfig implements SchedulingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(SchedulingConfig.class);

    private final ScheduleProperties props;
    private final ScheduledAcquisitionJob job;

    public SchedulingConfig(ScheduleProperties props, ScheduledAcquisitionJob job) {
        this.props = props;
        this.job = job;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        log.info(
                "[schedule] enabled: ds={} scope={} initialDelay={} fixedDelay={}",
                props.dataSourceId(),
                props.scope(),
                props.initialDelay(),
                props.fixedDelay());
        registrar.addFixedDelayTask(
                new IntervalTask(job::runOnce, props.fixedDelay(), props.initialDelay()));
    }
}
