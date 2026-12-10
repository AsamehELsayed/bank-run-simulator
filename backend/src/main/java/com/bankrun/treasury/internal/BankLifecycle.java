package com.bankrun.treasury.internal;

import com.bankrun.treasury.BankStatus;
import com.bankrun.treasury.FailureReason;
import java.util.Optional;

/** Pure bank state machine: OPERATING to FAILED; FAILED is terminal. */
public final class BankLifecycle {

    private BankLifecycle() {}

    /**
     * Failure assessment after a waterfall attempt. A plan that does not cover the need means ILLIQUID; a plan that
     * covers it but leaves net equity at zero or below means INSOLVENT; otherwise the bank survives.
     */
    public static Optional<FailureReason> assess(boolean covers, long netEquityAfter) {
        if (!covers) {
            return Optional.of(FailureReason.ILLIQUID);
        }
        if (netEquityAfter <= 0) {
            return Optional.of(FailureReason.INSOLVENT);
        }
        return Optional.empty();
    }

    /** OPERATING + reason gives FAILED. Any transition out of FAILED throws. */
    public static BankStatus transition(BankStatus current, FailureReason reason) {
        if (current == null || reason == null) {
            throw new IllegalArgumentException("status and reason are required");
        }
        if (current == BankStatus.FAILED) {
            throw new IllegalStateException("bank already FAILED; FAILED is terminal");
        }
        return BankStatus.FAILED;
    }
}
