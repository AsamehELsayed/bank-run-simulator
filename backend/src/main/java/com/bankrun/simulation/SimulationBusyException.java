package com.bankrun.simulation;

/** Too many runs are already queued or running; the caller may retry later. */
public class SimulationBusyException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	public SimulationBusyException(int maxPending) {
		super("Too many pending simulation runs (limit " + maxPending + ")");
	}
}
