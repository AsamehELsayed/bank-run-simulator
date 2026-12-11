package com.bankrun.simulation.internal.engine;

import com.bankrun.ledger.BatchOutcome;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;

/**
 * Mutable in-memory state of one run: customers as a structure of arrays indexed by ordinal, plus the settled outflow
 * per tick. {@link TickPlanner} marks deciders as QUEUED; {@link #apply} resolves them with the ledger result and must
 * be called only after that tick's transaction committed.
 */
public final class RunState {

    /** Customer lifecycle: {@code CALM -> QUEUED -> DONE}. */
    public enum Status { CALM, QUEUED, DONE }

    private static final int SHARE_SCALE = 6;

    private final CompiledBehaviour behaviour;
    private final byte[] segment;
    private final int[] degree;
    private final long initialDeposits;
    private final long[] balance;
    private final Status[] status;
    private final long[] target;
    private final long[] withdrawnToday;
    private final long[] outflowByTick;

    private long day;
    private int queueLen;
    private int panicked;
    private long settledMinor;
    private long settledCount;

    public RunState(CompiledBehaviour behaviour, GeneratedCustomers customers, int ticks) {
        int n = customers.size();
        this.behaviour = behaviour;
        this.segment = customers.segment();
        this.degree = customers.degree();
        this.initialDeposits = customers.total();
        this.balance = customers.opening().clone();
        this.status = new Status[n];
        Arrays.fill(status, Status.CALM);
        this.target = new long[n];
        this.withdrawnToday = new long[n];
        this.outflowByTick = new long[ticks];
    }

    /**
     * Applies the ledger result of tick {@code t}.
     *
     * @param outcomes      aligned with {@code decisions}
     * @param balancesAfter aligned with {@code decisions}; refreshes the balance mirror
     */
    public void apply(int t, TickDecisions decisions, BatchOutcome[] outcomes, long[] balancesAfter) {
        if (outcomes.length != decisions.size() || balancesAfter.length != decisions.size()) {
            throw new IllegalArgumentException("Ledger result is not aligned with the decisions");
        }
        for (int k = 0; k < outcomes.length; k++) {
            int i = decisions.customerIdx()[k];
            balance[i] = balancesAfter[k];
            switch (outcomes[k]) {
                case SETTLED -> {
                    long amount = decisions.amount()[k];
                    target[i] -= amount;
                    withdrawnToday[i] = Math.addExact(withdrawnToday[i], amount);
                    outflowByTick[t] = Math.addExact(outflowByTick[t], amount);
                    settledMinor = Math.addExact(settledMinor, amount);
                    settledCount++;
                    if (target[i] <= 0 || balance[i] <= 0) {
                        done(i);
                    }
                }
                case REJECTED_INSUFFICIENT_FUNDS -> done(i);
                // the customer stays queued
                case REJECTED_BANK_FAILED, REJECTED_GATE_CLOSED -> { }
            }
        }
    }

    public int size() {
        return balance.length;
    }

    public CompiledBehaviour behaviour() {
        return behaviour;
    }

    public Status status(int i) {
        return status[i];
    }

    public long balance(int i) {
        return balance[i];
    }

    public long initialDepositsMinor() {
        return initialDeposits;
    }

    public long settledTotalMinor() {
        return settledMinor;
    }

    public long settledCount() {
        return settledCount;
    }

    /** Number of QUEUED customers; meaningful once the tick's result has been applied. */
    public int queueLen() {
        return queueLen;
    }

    /** Cumulative settled outflow / initial deposits, scale 6 FLOOR. */
    public BigDecimal outflowShare() {
        return new BigDecimal(settledMinor).divide(new BigDecimal(initialDeposits), SHARE_SCALE, RoundingMode.FLOOR);
    }

    /** Customers that are no longer CALM / all customers, scale 6 FLOOR. */
    public BigDecimal panicShare() {
        return new BigDecimal(panicked).divide(new BigDecimal(size()), SHARE_SCALE, RoundingMode.FLOOR);
    }

    /** Settled outflow of ticks {@code [t - window, t - 1]} in ppm of the initial deposits. */
    long sharePpm(int t) {
        long window = 0L;
        for (int tick = Math.max(0, t - behaviour.contagionWindowTicks()); tick < t; tick++) {
            window = Math.addExact(window, outflowByTick[tick]);
        }
        return BehaviourModel.sharePpm(window, initialDeposits);
    }

    /** Resets the daily totals when the virtual day changes. */
    void startDay(long newDay) {
        if (newDay != day) {
            day = newDay;
            Arrays.fill(withdrawnToday, 0L);
        }
    }

    Segment segment(int i) {
        return Segment.fromCode(segment[i]);
    }

    int degree(int i) {
        return degree[i];
    }

    long target(int i) {
        return target[i];
    }

    long withdrawnToday(int i) {
        return withdrawnToday[i];
    }

    /** {@code CALM -> QUEUED}: the customer decided to withdraw {@code amount}. */
    void queue(int i, long amount) {
        status[i] = Status.QUEUED;
        target[i] = amount;
        queueLen++;
        panicked++;
    }

    /** {@code QUEUED -> DONE}. */
    void done(int i) {
        status[i] = Status.DONE;
        target[i] = 0L;
        queueLen--;
    }
}
