package com.eda.config;

import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Explicit opt-in Stage 2 MVP settings. Default disabled and empty allowlist (fail-closed).
 */
@ConfigurationProperties(prefix = "eda.mvp")
public record MvpProperties(
        boolean enabled,
        boolean allowPlainLoopbackHttp,
        boolean schedulerEnabled,
        long schedulerPollMs,
        List<String> allowedEndpoints,
        Map<String, String> credentials
) {
    public MvpProperties {
        allowedEndpoints = allowedEndpoints == null ? List.of() : List.copyOf(allowedEndpoints);
        credentials = credentials == null ? Map.of() : Map.copyOf(credentials);
        if (schedulerPollMs <= 0) schedulerPollMs = 5000L;
    }
}
