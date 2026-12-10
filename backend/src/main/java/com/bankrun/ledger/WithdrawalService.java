package com.bankrun.ledger;

/** Idempotent customer withdrawals. */
public interface WithdrawalService {

    /**
     * Returns a committed SETTLED or REJECTED result (replays have {@code replayed=true}). REJECTED carries
     * {@link RejectReason#INSUFFICIENT_FUNDS} or {@link RejectReason#BANK_FAILED} (the bank is FAILED, terminal).
     * Throws for invalid key, unknown or non-withdrawable account, currency mismatch, key reuse and liquidity
     * shortfall on a bank without liquidity management; in those cases nothing is persisted.
     */
    WithdrawalResult withdraw(WithdrawalCommand command);
}
