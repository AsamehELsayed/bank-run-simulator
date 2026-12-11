package com.bankrun.simulation.web;

/** Immutable fields only, so a replay returns identical bytes. */
record StartRunResponseBody(long runId, long scenarioId, long seed, int customers, long durationHours,
                            String statusUrl, String streamUrl, String reportUrl) {}
