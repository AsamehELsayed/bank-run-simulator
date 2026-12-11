package com.bankrun.ledger;

import java.util.Currency;

/** Accounts opened by one batch; {@code accountIds} ascend and are aligned with the opening balances. */
public record OpenedDepositAccounts(long bankId, Currency currency, long[] accountIds, long totalMinor) {}
