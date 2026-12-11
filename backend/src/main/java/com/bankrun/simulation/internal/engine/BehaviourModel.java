package com.bankrun.simulation.internal.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * The pure behaviour model (D7): integer arithmetic only, no state, no randomness (draws are made by the caller).
 */
public final class BehaviourModel {

    /** Probability 1 in nano units; also the bound of the decision draw. */
    public static final long NANO_ONE = 1_000_000_000L;

    private static final long MICRO_ONE = 1_000_000L;
    private static final long REF_DEGREE = 10L;
    private static final BigDecimal PPM = new BigDecimal("1000000");

    private BehaviourModel() {
    }

    /** {@code S_t}: the sum of the linearly decaying shocks active at tick {@code t}. */
    public static long shock(CompiledBehaviour c, int t) {
        long sum = 0L;
        for (CompiledBehaviour.Shock shock : c.shocks()) {
            long age = (long) t - shock.startTick();
            if (age >= 0 && age < shock.decayTicks()) {
                sum = Math.addExact(sum, Math.floorDiv(
                        Math.multiplyExact(shock.peak(), shock.decayTicks() - age), (long) shock.decayTicks()));
            }
        }
        return sum;
    }

    /** Trailing settled outflow as parts per million of the initial deposits, FLOOR. */
    public static long sharePpm(long windowOutflowMinor, long initialDepositsMinor) {
        return new BigDecimal(windowOutflowMinor).multiply(PPM)
                .divide(new BigDecimal(initialDepositsMinor), 0, RoundingMode.FLOOR)
                .longValueExact();
    }

    /** {@code C_t}: the contagion term for the given outflow share. */
    public static long contagion(CompiledBehaviour c, long sharePpm) {
        return Math.floorDiv(Math.multiplyExact(c.contagion(), sharePpm), MICRO_ONE);
    }

    /** Withdrawal probability of one customer at tick {@code t}, nano units in {@code [0, 1e9]}. */
    public static long probability(CompiledBehaviour c, int t, long sharePpm, Segment segment, int degree,
            long balanceMinor) {
        return probability(c, shock(c, t), contagion(c, sharePpm), t >= c.raiseTick(), segment, degree,
                balanceMinor);
    }

    /** Same, with the per-tick terms computed once by the caller. */
    static long probability(CompiledBehaviour c, long shock, long contagion, boolean relieved, Segment segment,
            int degree, long balanceMinor) {
        long byDegree = Math.floorDiv(Math.multiplyExact(contagion, (long) degree), REF_DEGREE);
        long penalty = balanceMinor > c.insuranceCapMinor() ? c.uninsured() : 0L;
        long inner = Math.addExact(Math.addExact(shock, byDegree), penalty);
        long p = Math.addExact(c.base(),
                Math.floorDiv(Math.multiplyExact(c.multiplierMicro(segment), inner), MICRO_ONE));
        if (relieved) {
            p -= c.relief();
        }
        return Math.max(0L, Math.min(NANO_ONE, p));
    }

    /** {@code min(balance, max(1, floor(balance * fraction)))}; 0 only for an empty balance. */
    public static long amount(long balanceMinor, long fractionMicro) {
        long share = Math.floorDiv(Math.multiplyExact(balanceMinor, fractionMicro), MICRO_ONE);
        return Math.min(balanceMinor, Math.max(1L, share));
    }
}
