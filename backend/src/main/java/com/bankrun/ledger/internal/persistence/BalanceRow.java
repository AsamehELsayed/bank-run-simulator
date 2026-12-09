package com.bankrun.ledger.internal.persistence;

/** A row of {@code account_balance}; {@code balanceMinor} is in the natural sign (normalSign * SUM(postings)). */
public record BalanceRow(long accountId, String currency, int normalSign, boolean allowNegative, long balanceMinor) {}
