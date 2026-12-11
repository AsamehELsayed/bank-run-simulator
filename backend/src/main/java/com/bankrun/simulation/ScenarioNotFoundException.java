package com.bankrun.simulation;

/** No scenario with this id. */
public class ScenarioNotFoundException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	private final long scenarioId;

	public ScenarioNotFoundException(long scenarioId) {
		super("Scenario not found: " + scenarioId);
		this.scenarioId = scenarioId;
	}

	public long scenarioId() {
		return scenarioId;
	}
}
