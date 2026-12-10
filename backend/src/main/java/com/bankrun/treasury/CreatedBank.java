package com.bankrun.treasury;

import java.util.List;

/** Immutable result of {@link TreasuryService#createBank}; identical for the original call and a replay except {@code replayed}. */
public record CreatedBank(long bankId, String name, String currency, long initialEquityMinor,
                          BankAccountIds accounts, List<Long> depositAccountIds, boolean replayed) {

    public CreatedBank {
        depositAccountIds = List.copyOf(depositAccountIds);
    }
}
