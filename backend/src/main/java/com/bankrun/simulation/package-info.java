/**
 * Simulation module: owns scenarios, the virtual clock and synthetic customer
 * behaviour (seeded, deterministic) for the economic run.
 *
 * <p>Intended dependency direction: simulation depends on ledger (simulation to ledger)
 * and publishes events for other modules.
 */
@ApplicationModule(displayName = "Simulation")
package com.bankrun.simulation;

import org.springframework.modulith.ApplicationModule;
