package com.bankrun.treasury.internal;

import java.util.List;

/**
 * Result of the pure planner. The entries are only a proposal: when {@link #covers()} is false the executor posts
 * nothing and fails the bank as ILLIQUID.
 *
 * @param raisedMinor           cash added to the reserve by the entries (sum of CASH legs); never exceeds the need
 * @param remainingMinor        need not covered
 * @param realizedLossMinor     sum of FIRE_SALE_LOSS legs (price discount losses; CB penalty fees are not included)
 * @param cbOutstandingAfterMinor CB_BORROWING balance after the plan
 */
public record WaterfallPlan(
        List<PlannedEntry> entries,
        long raisedMinor,
        long remainingMinor,
        long realizedLossMinor,
        long cbOutstandingAfterMinor) {

    public WaterfallPlan {
        entries = List.copyOf(entries);
    }

    public boolean covers() {
        return remainingMinor == 0;
    }
}
