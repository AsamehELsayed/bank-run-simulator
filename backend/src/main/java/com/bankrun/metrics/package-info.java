/**
 * Metrics module: owns results and indicators (LCR, survival horizon, fire-sale losses).
 * Read-only with respect to other modules' state and event-driven. It owns {@code metric_snapshot}.
 *
 * <p>Dependency direction: metrics listens to events published by simulation and reads run state through
 * the simulation API. Simulation never depends on metrics.
 */
@ApplicationModule(displayName = "Metrics")
package com.bankrun.metrics;

import org.springframework.modulith.ApplicationModule;
