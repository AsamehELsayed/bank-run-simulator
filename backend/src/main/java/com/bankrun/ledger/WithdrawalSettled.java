package com.bankrun.ledger;

import java.time.Instant;

/** Event published (inside the transaction) when a withdrawal is settled. Primitives, String and Instant only. */
public record WithdrawalSettled(long withdrawalId, long bankId, long accountId, long journalEntryId,
                                long amountMinor, String currency, Instant settledAt) {}
