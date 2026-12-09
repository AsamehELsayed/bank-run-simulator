package com.bankrun.ledger.internal;

import com.bankrun.common.Money;

/** Pure withdrawal decision on natural-sign balances. */
public final class WithdrawalDecision {

    public enum Outcome { APPROVE, REJECT_INSUFFICIENT_FUNDS, LIQUIDITY_SHORTFALL }

    private WithdrawalDecision() {}

    /** Customer funds are checked first, then the cash reserve. All three amounts must share one currency. */
    public static Outcome decide(Money customerAvailable, Money reserveAvailable, Money amount) {
        if (!customerAvailable.isGreaterThanOrEqualTo(amount)) {
            return Outcome.REJECT_INSUFFICIENT_FUNDS;
        }
        if (!reserveAvailable.isGreaterThanOrEqualTo(amount)) {
            return Outcome.LIQUIDITY_SHORTFALL;
        }
        return Outcome.APPROVE;
    }
}
