package com.eda.platform;

/** A per-request trusted catalog snapshot. P6 uses fixed service; P7-A reloads append-only registry. */
@FunctionalInterface
public interface PlatformRunProvider {
    PlatformRunServiceV2 current(String authenticatedPrincipal, PlatformPlanningV2.Selection selection, Long sequence);
}
