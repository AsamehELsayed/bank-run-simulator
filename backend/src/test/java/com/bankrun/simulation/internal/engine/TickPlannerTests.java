package com.bankrun.simulation.internal.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.ledger.BatchOutcome;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class TickPlannerTests {

    private static final TickPlanner.PolicyState OPEN = new TickPlanner.PolicyState(false);
    private static final TickPlanner.PolicyState CLOSED = new TickPlanner.PolicyState(true);
    private static final long NONE = Long.MAX_VALUE;
    private static final int TICKS = 900;

    /** Every CALM customer decides in every tick and wants the whole balance. */
    private static CompiledBehaviour certain(long dailyLimit) {
        return new CompiledBehaviour(300, BehaviourModel.NANO_ONE, List.of(), 0, 72, 0, 1_000_000, 1_000_000,
                1_000_000, 1_000_000, 1_000_000, 0, Integer.MAX_VALUE, 0, dailyLimit);
    }

    /** At least one customer in twenty decides per tick; no contagion, so customers are independent. */
    private static CompiledBehaviour sometimes(long insuranceCap, long relief) {
        return new CompiledBehaviour(300, 50_000_000, List.of(), 0, 72, 100_000_000, 1_000_000, 1_000_000,
                1_000_000, 500_000, 1_000_000, relief, 0, insuranceCap, NONE);
    }

    private static GeneratedCustomers customers(long... balances) {
        int[] degree = new int[balances.length];
        Arrays.fill(degree, 5);
        return new GeneratedCustomers(new byte[balances.length], balances, degree, Arrays.stream(balances).sum());
    }

    private static long[] ascendingBalances(int n) {
        long[] balances = new long[n];
        for (int i = 0; i < n; i++) {
            balances[i] = 1_000L * (i + 1);
        }
        return balances;
    }

    private static SplittableRandom[] streams(int n) {
        return TickPlanner.customerStreams(new SplittableRandom(7), n);
    }

    /** Applies a ledger result in which every request settled. */
    private static void settleAll(RunState state, int t, TickDecisions decisions) {
        BatchOutcome[] outcomes = new BatchOutcome[decisions.size()];
        Arrays.fill(outcomes, BatchOutcome.SETTLED);
        long[] after = new long[decisions.size()];
        for (int k = 0; k < after.length; k++) {
            after[k] = state.balance(decisions.customerIdx()[k]) - decisions.amount()[k];
        }
        state.apply(t, decisions, outcomes, after);
    }

    @Test
    void settledCustomersAreDoneAndCounted() {
        RunState state = new RunState(certain(NONE), customers(100, 200, 700), TICKS);
        SplittableRandom[] cust = streams(3);

        TickDecisions first = TickPlanner.plan(state, 0, OPEN, cust, new SplittableRandom(1));
        settleAll(state, 0, first);
        TickDecisions second = TickPlanner.plan(state, 1, OPEN, cust, new SplittableRandom(1));

        assertThat(first.deciders()).isEqualTo(3);
        assertThat(Arrays.stream(first.amount()).sum()).isEqualTo(1_000);
        assertThat(second.deciders()).isZero();
        assertThat(second.isEmpty()).isTrue();
        assertThat(state.queueLen()).isZero();
        assertThat(state.settledCount()).isEqualTo(3);
        assertThat(state.outflowShare().toPlainString()).isEqualTo("1.000000");
        assertThat(state.panicShare().toPlainString()).isEqualTo("1.000000");
        assertThat(state.sharePpm(1)).isEqualTo(1_000_000);
        assertThat(state.sharePpm(73)).isZero();
    }

    @Test
    void closedGateMakesNoRequestsAndGrowsTheQueue() {
        RunState state = new RunState(sometimes(NONE, 0), customers(ascendingBalances(200)), TICKS);
        SplittableRandom[] cust = streams(200);
        int previous = 0;

        for (int t = 0; t < 5; t++) {
            TickDecisions decisions = TickPlanner.plan(state, t, CLOSED, cust, new SplittableRandom(1));
            assertThat(decisions.isEmpty()).isTrue();
            assertThat(decisions.deciders()).isEqualTo(state.queueLen());
            assertThat(state.queueLen()).isGreaterThan(previous);
            previous = state.queueLen();
        }
        TickDecisions reopened = TickPlanner.plan(state, 5, OPEN, cust, new SplittableRandom(1));

        assertThat(reopened.size()).isGreaterThanOrEqualTo(previous);
        assertThat(state.settledTotalMinor()).isZero();
    }

    @Test
    void dailyLimitCapsEachVirtualDay() {
        RunState state = new RunState(certain(300_000), customers(1_000_000), TICKS);
        SplittableRandom[] cust = streams(1);
        SplittableRandom arrival = new SplittableRandom(1);

        for (int t = 0; t < TICKS; t++) {
            TickDecisions decisions = TickPlanner.plan(state, t, OPEN, cust, arrival);
            // day = tick start / 86400: 288 ticks per day
            long expected = t == 0 || t == 288 || t == 576 ? 300_000 : t == 864 ? 100_000 : 0;
            assertThat(Arrays.stream(decisions.amount()).sum()).as("tick %d", t).isEqualTo(expected);
            assertThat(decisions.deciders()).as("tick %d", t).isEqualTo(t <= 864 ? 1 : 0);
            settleAll(state, t, decisions);
        }

        assertThat(state.status(0)).isEqualTo(RunState.Status.DONE);
        assertThat(state.balance(0)).isZero();
    }

    @Test
    void queuedAmountIsCappedAtTheCurrentBalance() {
        RunState state = new RunState(certain(NONE), customers(1_000, 500), TICKS);
        SplittableRandom[] cust = streams(2);
        TickDecisions first = TickPlanner.plan(state, 0, OPEN, cust, new SplittableRandom(1));
        // the ledger gate was closed and another writer took money out meanwhile
        BatchOutcome[] outcomes = {BatchOutcome.REJECTED_GATE_CLOSED, BatchOutcome.REJECTED_GATE_CLOSED};
        long[] after = new long[2];
        for (int k = 0; k < 2; k++) {
            after[k] = first.customerIdx()[k] == 0 ? 400 : 0;
        }
        state.apply(0, first, outcomes, after);

        TickDecisions second = TickPlanner.plan(state, 1, OPEN, cust, new SplittableRandom(1));

        assertThat(second.customerIdx()).containsExactly(0);
        assertThat(second.amount()).containsExactly(400);
        assertThat(state.status(1)).isEqualTo(RunState.Status.DONE);
    }

    @Test
    void insufficientFundsEndsTheCustomer() {
        RunState state = new RunState(certain(NONE), customers(1_000), TICKS);
        TickDecisions decisions = TickPlanner.plan(state, 0, OPEN, streams(1), new SplittableRandom(1));

        state.apply(0, decisions, new BatchOutcome[] {BatchOutcome.REJECTED_INSUFFICIENT_FUNDS}, new long[] {10});

        assertThat(state.status(0)).isEqualTo(RunState.Status.DONE);
        assertThat(state.queueLen()).isZero();
        assertThat(state.settledTotalMinor()).isZero();
    }

    @Test
    void leversDoNotShiftAnyRandomSequence() {
        int n = 300;
        long[] balances = ascendingBalances(n);
        long lowCap = 100_000;
        long highCap = 200_000;
        RunState low = new RunState(sometimes(lowCap, 0), customers(balances), TICKS);
        RunState high = new RunState(sometimes(highCap, 0), customers(balances), TICKS);
        RunState gated = new RunState(sometimes(lowCap, 20_000_000), customers(balances), TICKS);
        SplittableRandom[] lowCust = streams(n);
        SplittableRandom[] highCust = streams(n);
        SplittableRandom[] gatedCust = streams(n);

        for (int t = 0; t < 20; t++) {
            settleAll(low, t, TickPlanner.plan(low, t, OPEN, lowCust, new SplittableRandom(t)));
            settleAll(high, t, TickPlanner.plan(high, t, OPEN, highCust, new SplittableRandom(t)));
            TickPlanner.plan(gated, t, CLOSED, gatedCust, new SplittableRandom(t));
        }

        for (int i = 0; i < n; i++) {
            // only balances in (lowCap, highCap] are affected by the cap
            if (balances[i] <= lowCap || balances[i] > highCap) {
                assertThat(high.status(i)).as("customer %d", i).isEqualTo(low.status(i));
                assertThat(high.balance(i)).as("customer %d", i).isEqualTo(low.balance(i));
            }
            long next = lowCust[i].nextLong();
            assertThat(highCust[i].nextLong()).isEqualTo(next);
            assertThat(gatedCust[i].nextLong()).isEqualTo(next);
        }
    }

    @Test
    void arrivalOrderIsASeededPermutation() {
        int n = 100;
        TickDecisions first = planAll(n, 3);
        TickDecisions again = planAll(n, 3);
        TickDecisions other = planAll(n, 4);

        assertThat(again.customerIdx()).containsExactly(first.customerIdx());
        assertThat(again.amount()).containsExactly(first.amount());
        assertThat(other.customerIdx()).isNotEqualTo(first.customerIdx())
                .containsExactlyInAnyOrder(first.customerIdx());
        int[] sorted = first.customerIdx().clone();
        Arrays.sort(sorted);
        assertThat(first.customerIdx()).isNotEqualTo(sorted);
        for (int k = 0; k < n; k++) {
            assertThat(sorted[k]).isEqualTo(k);
            assertThat(first.amount()[k]).isEqualTo(1_000L * (first.customerIdx()[k] + 1));
        }
    }

    private static TickDecisions planAll(int n, long arrivalSeed) {
        RunState state = new RunState(certain(NONE), customers(ascendingBalances(n)), TICKS);
        return TickPlanner.plan(state, 0, OPEN, streams(n), new SplittableRandom(arrivalSeed));
    }
}
