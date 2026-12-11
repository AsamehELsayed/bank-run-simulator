package com.bankrun.simulation.internal.engine;

import java.util.Arrays;
import java.util.SplittableRandom;

/** Decides, in memory, who asks to withdraw what in one tick (D6, D7). */
public final class TickPlanner {

    private static final long SECONDS_PER_DAY = 86_400L;

    /** The lever state that policy events change during a run. */
    public record PolicyState(boolean gateClosed) {}

    private TickPlanner() {
    }

    /** One stream per customer, split from {@code behaviourRoot} in ascending ordinal order. */
    public static SplittableRandom[] customerStreams(SplittableRandom behaviourRoot, int n) {
        SplittableRandom[] streams = new SplittableRandom[n];
        for (int i = 0; i < n; i++) {
            streams[i] = behaviourRoot.split();
        }
        return streams;
    }

    /**
     * Plans tick {@code t} from the state at the end of tick {@code t-1}. Every customer consumes exactly 2 draws,
     * whatever its state (common random numbers). Deciders become QUEUED in {@code state}; with the gate closed there
     * are no requests. Requests are collected in ascending ordinal order, then Fisher-Yates shuffled.
     */
    public static TickDecisions plan(RunState state, int t, PolicyState policy, SplittableRandom[] cust,
            SplittableRandom arrival) {
        int n = state.size();
        if (cust.length != n) {
            throw new IllegalArgumentException("One stream per customer is required");
        }
        CompiledBehaviour c = state.behaviour();
        // the daily limit uses the day of the tick start, not of its end
        state.startDay((long) t * c.tickSeconds() / SECONDS_PER_DAY);
        long shock = BehaviourModel.shock(c, t);
        long contagion = BehaviourModel.contagion(c, state.sharePpm(t));
        boolean relieved = t >= c.raiseTick();
        long fractionBound = c.maxFractionMicro() - c.minFractionMicro() + 1;

        int[] idx = new int[n];
        long[] amounts = new long[n];
        int size = 0;
        int deciders = 0;
        for (int i = 0; i < n; i++) {
            long decision = cust[i].nextLong(BehaviourModel.NANO_ONE);
            long fraction = c.minFractionMicro() + cust[i].nextLong(fractionBound);
            RunState.Status status = state.status(i);
            if (status == RunState.Status.DONE) {
                continue;
            }
            long balance = state.balance(i);
            if (status == RunState.Status.CALM) {
                if (balance <= 0 || decision >= BehaviourModel.probability(c, shock, contagion, relieved,
                        state.segment(i), state.degree(i), balance)) {
                    continue;
                }
                state.queue(i, BehaviourModel.amount(balance, fraction));
            } else if (balance <= 0) {
                state.done(i);
                continue;
            }
            deciders++;
            if (policy.gateClosed()) {
                continue;
            }
            long allowance = c.dailyLimitMinor() - state.withdrawnToday(i);
            long request = Math.min(Math.min(state.target(i), balance), allowance);
            if (request > 0) {
                idx[size] = i;
                amounts[size] = request;
                size++;
            }
        }
        shuffle(idx, amounts, size, arrival);
        return new TickDecisions(Arrays.copyOf(idx, size), Arrays.copyOf(amounts, size), deciders);
    }

    private static void shuffle(int[] idx, long[] amounts, int size, SplittableRandom arrival) {
        for (int i = size - 1; i > 0; i--) {
            int j = arrival.nextInt(i + 1);
            int index = idx[i];
            idx[i] = idx[j];
            idx[j] = index;
            long amount = amounts[i];
            amounts[i] = amounts[j];
            amounts[j] = amount;
        }
    }
}
