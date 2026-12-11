package com.bankrun.simulation.internal.engine;

/**
 * The withdrawals to post for one tick, in arrival order (= priority). The arrays are not copied: read-only.
 *
 * @param customerIdx customer ordinals, distinct
 * @param amount      requested minor units, aligned, all positive
 * @param deciders    customers that wanted to withdraw this tick (new and queued), including those blocked by the
 *                    gate or the daily limit, so {@code deciders >= size()}
 */
public record TickDecisions(int[] customerIdx, long[] amount, int deciders) {

    public TickDecisions {
        if (customerIdx.length != amount.length || deciders < customerIdx.length) {
            throw new IllegalArgumentException("Inconsistent tick decisions");
        }
    }

    public int size() {
        return customerIdx.length;
    }

    /** True if there is nothing to post (a ledger batch needs at least one request). */
    public boolean isEmpty() {
        return customerIdx.length == 0;
    }
}
