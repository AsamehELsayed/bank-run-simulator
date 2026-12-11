package com.bankrun.ledger;

import com.bankrun.common.Money;
import java.util.Set;

/**
 * Ledger-owned SPI through which the withdrawal path asks a liquidity manager (the treasury module) for cash.
 * The ledger never depends on the implementer: dependency inversion keeps the module graph acyclic (M2 plan D1).
 * All methods run inside the withdrawal transaction.
 */
public interface LiquidityPort {

    /**
     * No locks held yet. Extra bank-level account ids to lock together with the customer account and the cash
     * reserve, in one ascending-id statement (M2 plan D2). Empty means the bank is not managed.
     */
    Set<Long> withdrawalLockSet(long bankId);

    /** All locks held. True if the bank is FAILED. */
    boolean isFailed(long bankId);

    /**
     * MANDATORY tx, locks held. Raises at least {@code shortfall} into the CASH_RESERVE through ledger entries keyed
     * {@code journalKeyPrefix + suffix}. May mark the bank FAILED: illiquid returns {@link LiquidityResult#BANK_FAILED}
     * with nothing posted, insolvent still returns {@link LiquidityResult#RAISED}.
     */
    LiquidityResult raiseCash(long bankId, Money shortfall, String journalKeyPrefix, String createdBy);

    /** All locks held. True if withdrawals are currently gated for the bank. */
    default boolean isWithdrawalGateClosed(long bankId) {
        return false;
    }

    /**
     * All locks held. Conservative cash the waterfall could raise now: if need &lt;= raisableCash then
     * raiseCash(need) covers it. 0 if failed or unmanaged.
     */
    default long raisableCash(long bankId) {
        return 0L;
    }

    /** {@link #raiseCash(long, Money, String, String)} with the simulation stamp for the posted entries. */
    default LiquidityResult raiseCash(long bankId, Money shortfall, String journalKeyPrefix, String createdBy,
                                      Long simRunId, Long simTime) {
        return raiseCash(bankId, shortfall, journalKeyPrefix, createdBy);
    }
}
