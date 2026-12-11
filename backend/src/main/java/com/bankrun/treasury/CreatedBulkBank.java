package com.bankrun.treasury;

/** Result of {@link TreasuryService#createBulkBank}; {@code depositAccountIds} ascend and align with the deposits. */
public record CreatedBulkBank(long bankId, String currency, long initialEquityMinor, BankAccountIds accounts,
                              long[] depositAccountIds) {}
