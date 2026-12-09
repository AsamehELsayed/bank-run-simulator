/**
 * Metrics module: owns results and indicators (LCR, survival horizon, fire-sale losses).
 * Read-only with respect to other modules' state and event-driven.
 *
 * <p>Intended dependency direction: metrics listens to events published by the other
 * modules and does not call into them.
 */
@ApplicationModule(displayName = "Metrics")
package com.bankrun.metrics;

import org.springframework.modulith.ApplicationModule;
