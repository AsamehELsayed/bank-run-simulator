package com.bankrun.metrics.internal;

/** Final figures of a run. Ratios are strings, money is integer minor units; null when there is no data. */
public record RunReport(long runId, long scenarioId, long seed, int customers, String status, String outcome,
                        String failureReason, Long failedAtSimTime, String currency, Long initialDepositsMinor,
                        Long finalDepositsMinor, long totalWithdrawnMinor, String outflowShareAt24h,
                        String outflowShareFinal, String minLcr, Integer minSurvivalHorizonHours,
                        Integer peakQueueLen, String peakPanicShare, Long realizedLossesMinor,
                        Long finalEquityMinor, long withdrawalsSettled, int snapshotCount, String resultSha256) {}
