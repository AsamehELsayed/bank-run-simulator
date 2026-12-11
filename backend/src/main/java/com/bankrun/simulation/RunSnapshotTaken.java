package com.bankrun.simulation;

/** One hourly snapshot of a run, published inside the tick transaction. Ratios are plain scale-6 strings. */
public record RunSnapshotTaken(long runId, long simTime, String bankStatus, String currency, long depositsMinor,
                               long insuredDepositsMinor, long uninsuredDepositsMinor, long cashMinor,
                               long hqlaL1Minor, long hqlaL2aMinor, long loansMinor, long cbBorrowingMinor,
                               long realizedLossesMinor, long equityMinor, long hqlaAfterHaircutMinor, String lcr,
                               boolean lcrCompliant, int survivalHorizonHours, String outflowShare,
                               String panicShare, long outflowMinorSinceLast, long withdrawalsSettledTotal,
                               int queueLen, boolean gateClosed, boolean centralBankFacilityEnabled) {}
