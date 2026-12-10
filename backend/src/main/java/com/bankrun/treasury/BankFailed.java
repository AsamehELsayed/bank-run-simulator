package com.bankrun.treasury;

import java.time.Instant;

/**
 * Application event published inside the transaction that moves a bank from OPERATING to FAILED.
 *
 * @param reason         {@link FailureReason} name
 * @param triggeredByKey journal key base of the withdrawal that triggered the failure
 * @param failedAt       database audit timestamp (never an input to economic logic)
 */
public record BankFailed(long bankId, String reason, String triggeredByKey, Instant failedAt) {}
