package com.bankrun.ledger;

/** Outcome of {@link LiquidityPort#raiseCash}. */
public enum LiquidityResult {
    /** At least the shortfall was moved into the cash reserve (the bank may still have been marked FAILED). */
    RAISED,
    /** The bank cannot raise the shortfall and is FAILED; nothing was posted. */
    BANK_FAILED,
    /** No liquidity management for this bank; the caller keeps the M1 behaviour. */
    UNSUPPORTED
}
