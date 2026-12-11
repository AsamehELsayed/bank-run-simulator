package com.bankrun.ledger;

/**
 * Result of one withdrawal batch. {@code outcomes} and {@code balancesAfter} (natural sign) are aligned with the
 * request arrays.
 */
public record BatchWithdrawalResult(BatchOutcome[] outcomes, long[] balancesAfter, int settledCount, long settledMinor,
                                    int waterfallCalls, boolean bankFailed, long reserveAfterMinor) {}
