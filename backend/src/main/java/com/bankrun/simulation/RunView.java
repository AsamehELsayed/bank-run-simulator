package com.bankrun.simulation;

/** Read model of one run; the outcome, failure, error and result fields are null until set. */
public record RunView(long runId, long scenarioId, long seed, int customers, long durationSimSeconds,
                      RunStatus status, RunOutcome outcome, String failureReason, Long failedAtSimTime,
                      Long bankId, long simTime, int snapshotCount, String resultSha256, String errorCode) {}
