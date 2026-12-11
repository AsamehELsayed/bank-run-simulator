package com.bankrun.simulation.internal.persistence;

public record SimRunRow(long id, long scenarioId, String idempotencyKey, String requestSha256, long seed,
                        int customerCount, long durationSimSeconds, int tickSimSeconds, String params,
                        String paramsSha256, String status, Long bankId, long simTime, int snapshotCount,
                        String outcome, String failureReason, Long failedAtSimTime, String resultSha256,
                        String errorCode) {}
