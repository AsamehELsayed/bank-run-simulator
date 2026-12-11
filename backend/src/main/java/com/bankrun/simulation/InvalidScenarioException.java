package com.bankrun.simulation;

/** A scenario document (or a run override) that does not satisfy schemaVersion 1. */
public class InvalidScenarioException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	private final String field;

	/** @param field path of the offending field, e.g. {@code behaviour.shocks[0].atHour}; "$" for the document */
	public InvalidScenarioException(String field, String reason) {
		super(field + ": " + reason);
		this.field = field;
	}

	public String field() {
		return field;
	}
}
