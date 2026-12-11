package com.bankrun.simulation;

/** No simulation run with this id. */
public class RunNotFoundException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	private final long runId;

	public RunNotFoundException(long runId) {
		super("Run not found: " + runId);
		this.runId = runId;
	}

	public long runId() {
		return runId;
	}
}
