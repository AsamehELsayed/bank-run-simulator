package com.bankrun.simulation.internal.engine;

import com.bankrun.simulation.internal.scenario.ScenarioParams;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * Per-tick integer constants of one scenario (D6, D7). Probabilities are fixed-point {@code long} in nano units
 * (1e-9), multipliers and fractions in micro units (1e-6); money is minor units. Every rate is converted once, with a
 * single FLOOR. This fixed-point form is the approved exception to the BigDecimal rule for rates.
 *
 * @param base                 base probability per tick, nano
 * @param shocks               shocks in scenario order
 * @param contagion            contagion probability per tick at a trailing outflow share of 1, nano
 * @param contagionWindowTicks length of the trailing outflow window
 * @param uninsured            penalty per tick for a balance above the insurance cap, nano
 * @param relief               deposit-rate relief per tick once the raise applies, nano
 * @param raiseTick            first tick with relief; {@link Integer#MAX_VALUE} if there is no raise
 * @param insuranceCapMinor    deposit insurance cap
 * @param dailyLimitMinor      withdrawal limit per customer and virtual day; {@link Long#MAX_VALUE} if none
 */
public record CompiledBehaviour(
        int tickSeconds,
        long base,
        List<Shock> shocks,
        long contagion,
        int contagionWindowTicks,
        long uninsured,
        long retailMicro,
        long smeMicro,
        long corporateMicro,
        long minFractionMicro,
        long maxFractionMicro,
        long relief,
        int raiseTick,
        long insuranceCapMinor,
        long dailyLimitMinor) {

    private static final BigDecimal NANO_PER_UNIT = new BigDecimal("1000000000");
    private static final BigDecimal MINUTES_PER_HOUR = new BigDecimal("60");
    private static final int MICRO_DIGITS = 6;

    /** A shock that starts at {@code startTick} and decays linearly to zero over {@code decayTicks}. */
    public record Shock(int startTick, long peak, int decayTicks) {}

    public CompiledBehaviour {
        shocks = List.copyOf(shocks);
    }

    public static CompiledBehaviour compile(ScenarioParams params, int tickMinutes) {
        if (tickMinutes <= 0 || 60 % tickMinutes != 0) {
            throw new IllegalArgumentException("Tick minutes must divide one hour: " + tickMinutes);
        }
        ScenarioParams.Behaviour behaviour = params.behaviour();
        ScenarioParams.Policy policy = params.policy();
        ScenarioParams.DepositRateRaise raise = policy.depositRateRaise();
        int ticksPerHour = 60 / tickMinutes;
        List<Shock> shocks = behaviour.shocks().stream()
                .map(s -> new Shock(s.atHour() * ticksPerHour, nanoPerTick(s.peakPerHour(), tickMinutes),
                        s.decayHours() * ticksPerHour))
                .toList();
        Long limit = policy.withdrawalLimitPerDayMinor();
        return new CompiledBehaviour(
                tickMinutes * 60,
                nanoPerTick(behaviour.baseRatePerHour(), tickMinutes),
                shocks,
                nanoPerTick(behaviour.contagionPerHour(), tickMinutes),
                behaviour.contagionWindowHours() * ticksPerHour,
                nanoPerTick(behaviour.uninsuredPenaltyPerHour(), tickMinutes),
                micro(behaviour.segmentMultiplier().retail()),
                micro(behaviour.segmentMultiplier().sme()),
                micro(behaviour.segmentMultiplier().corporate()),
                micro(behaviour.withdrawFraction().min()),
                micro(behaviour.withdrawFraction().max()),
                nanoPerTick(raise.reliefPerHourPerBp().multiply(new BigDecimal(raise.bps())), tickMinutes),
                raise.atHour() == null ? Integer.MAX_VALUE : raise.atHour() * ticksPerHour,
                policy.depositInsuranceCapMinor(),
                limit == null ? Long.MAX_VALUE : limit);
    }

    public long multiplierMicro(Segment segment) {
        return switch (segment) {
            case RETAIL -> retailMicro;
            case SME -> smeMicro;
            case CORPORATE -> corporateMicro;
        };
    }

    /** {@code ratePerHour * 1e9 * tickMinutes / 60}, FLOOR. */
    private static long nanoPerTick(BigDecimal ratePerHour, int tickMinutes) {
        return ratePerHour.multiply(NANO_PER_UNIT)
                .multiply(new BigDecimal(tickMinutes))
                .divide(MINUTES_PER_HOUR, 0, RoundingMode.FLOOR)
                .longValueExact();
    }

    private static long micro(BigDecimal value) {
        return value.movePointRight(MICRO_DIGITS).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
    }
}
