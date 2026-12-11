package com.bankrun.simulation.internal.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;

class BehaviourModelPropertiesTests {

    private static final long CAP = 25_000_000L;
    /** Largest per-tick constant: rate 1 per hour on a 15-minute tick. */
    private static final long MAX_NANO = 250_000_000L;

    @Provide
    Arbitrary<CompiledBehaviour> behaviours() {
        Arbitrary<Long> nano = Arbitraries.longs().between(0, MAX_NANO);
        Arbitrary<Long> multiplier = Arbitraries.longs().between(0, 10_000_000);
        return Combinators.combine(nano, nano, nano, nano, nano, multiplier)
                .as((base, peak, contagion, uninsured, relief, m) -> new CompiledBehaviour(300, base,
                        List.of(new CompiledBehaviour.Shock(10, peak, 100)), contagion, 72, uninsured, m, m, m,
                        500_000, 1_000_000, relief, 50, CAP, Long.MAX_VALUE));
    }

    @Property
    void probabilityIsInRangeAndDeterministic(@ForAll("behaviours") CompiledBehaviour c,
            @ForAll @IntRange(max = 10_080) int t, @ForAll @LongRange(max = 1_000_000) long share,
            @ForAll Segment segment, @ForAll @IntRange(min = 1, max = 100) int degree,
            @ForAll @LongRange(min = 1, max = 2_000_000_000L) long balance) {
        long p = BehaviourModel.probability(c, t, share, segment, degree, balance);

        assertThat(p).isBetween(0L, BehaviourModel.NANO_ONE);
        assertThat(BehaviourModel.probability(c, t, share, segment, degree, balance)).isEqualTo(p);
    }

    @Property
    void probabilityNeverDecreasesWithShockShareDegreeOrUninsured(@ForAll("behaviours") CompiledBehaviour c,
            @ForAll @LongRange(max = MAX_NANO) long shock, @ForAll @LongRange(max = MAX_NANO) long moreShock,
            @ForAll @LongRange(max = 500_000) long share, @ForAll @LongRange(max = 500_000) long moreShare,
            @ForAll @IntRange(min = 1, max = 50) int degree, @ForAll @IntRange(max = 50) int moreDegree,
            @ForAll Segment segment) {
        long contagion = BehaviourModel.contagion(c, share);
        long p = BehaviourModel.probability(c, shock, contagion, false, segment, degree, CAP);

        assertThat(BehaviourModel.probability(c, shock + moreShock, contagion, false, segment, degree, CAP))
                .isGreaterThanOrEqualTo(p);
        assertThat(BehaviourModel.probability(c, shock, BehaviourModel.contagion(c, share + moreShare), false,
                segment, degree, CAP)).isGreaterThanOrEqualTo(p);
        assertThat(BehaviourModel.probability(c, shock, contagion, false, segment, degree + moreDegree, CAP))
                .isGreaterThanOrEqualTo(p);
        assertThat(BehaviourModel.probability(c, shock, contagion, false, segment, degree, CAP + 1))
                .isGreaterThanOrEqualTo(p);
    }

    @Property
    void reliefNeverRaisesTheProbability(@ForAll("behaviours") CompiledBehaviour c,
            @ForAll @LongRange(max = MAX_NANO) long shock, @ForAll @LongRange(max = MAX_NANO) long contagion,
            @ForAll Segment segment, @ForAll @IntRange(min = 1, max = 100) int degree,
            @ForAll @LongRange(min = 1, max = 2_000_000_000L) long balance) {
        assertThat(BehaviourModel.probability(c, shock, contagion, true, segment, degree, balance))
                .isLessThanOrEqualTo(
                        BehaviourModel.probability(c, shock, contagion, false, segment, degree, balance));
    }

    @Property
    void amountIsBetweenOneAndTheBalance(@ForAll @LongRange(min = 1, max = 2_000_000_000L) long balance,
            @ForAll @LongRange(min = 1, max = 1_000_000) long fraction) {
        assertThat(BehaviourModel.amount(balance, fraction)).isBetween(1L, balance);
    }
}
