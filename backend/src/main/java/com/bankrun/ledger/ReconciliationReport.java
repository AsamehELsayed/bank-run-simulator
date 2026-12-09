package com.bankrun.ledger;

import java.util.List;

/** Result of {@link LedgerService#reconcile(long)}; {@link #clean()} when all ledger invariants hold. */
public record ReconciliationReport(long bankId, long trialBalanceMinor, List<Long> unbalancedEntryIds,
                                   List<Long> driftedAccountIds) {

    public ReconciliationReport {
        unbalancedEntryIds = List.copyOf(unbalancedEntryIds);
        driftedAccountIds = List.copyOf(driftedAccountIds);
    }

    public boolean clean() {
        return trialBalanceMinor == 0L && unbalancedEntryIds.isEmpty() && driftedAccountIds.isEmpty();
    }
}
