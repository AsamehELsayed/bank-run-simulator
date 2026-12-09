package com.bankrun.ledger;

/** Idempotent customer withdrawals. */
public interface WithdrawalService {

    /**
     * Returns a committed SETTLED or REJECTED result (replays have {@code replayed=true}). Throws for invalid key,
     * unknown or non-withdrawable account, currency mismatch, key reuse and liquidity shortfall; in those cases
     * nothing is persisted.
     */
    WithdrawalResult withdraw(WithdrawalCommand command);
}
