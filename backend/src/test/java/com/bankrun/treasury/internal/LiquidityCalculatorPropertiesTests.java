package com.bankrun.treasury.internal;

import static com.bankrun.treasury.internal.LiquidityCalculatorTests.*;
import static org.assertj.core.api.Assertions.assertThat;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

class LiquidityCalculatorPropertiesTests {

    private static final long MAX = 1_000_000_000_000L;

    @Provide
    Arbitrary<Long> amounts() {
        return Arbitraries.frequencyOf(
                net.jqwik.api.Tuple.of(3, Arbitraries.longs().between(0, MAX)),
                net.jqwik.api.Tuple.of(3, Arbitraries.longs().between(0, 10_000)),
                net.jqwik.api.Tuple.of(1, Arbitraries.of(0L, 1L, 2L)));
    }

    @Provide
    Arbitrary<Long> bigLoans() {
        return Arbitraries.longs().between(1_000, MAX);
    }

    @Property(tries = 2000)
    void level2aNeverExceedsFortyPercentOfHqla(@ForAll("amounts") long cash, @ForAll("amounts") long l1,
                                               @ForAll("amounts") long l2a, @ForAll("amounts") long loans,
                                               @ForAll("amounts") long ins, @ForAll("amounts") long unins) {
        LiquidityFigures f = LiquidityCalculator.compute(in(cash, l1, l2a, loans, 0, ins, unins, true, false));
        // l2a <= floor(2/3 * level1)  =>  5 * l2a <= 2 * HQLA
        assertThat(Math.multiplyExact(f.level2aCounted(), 5L))
                .isLessThanOrEqualTo(Math.multiplyExact(f.hqlaAfterHaircut(), 2L));
        assertThat(f.hqlaAfterHaircut()).isEqualTo(f.level1() + f.level2aCounted());
    }

    @Property(tries = 2000)
    void survivalIsWithinBounds(@ForAll("amounts") long cash, @ForAll("amounts") long l1,
                                @ForAll("amounts") long l2a, @ForAll("amounts") long loans,
                                @ForAll("amounts") long ins, @ForAll("amounts") long unins,
                                @ForAll boolean cb, @ForAll boolean failed) {
        LiquidityFigures f = LiquidityCalculator.compute(in(cash, l1, l2a, loans, 0, ins, unins, cb, failed));
        assertThat(f.survivalHours()).isBetween(0, 720);
        if (f.survivalCapped()) {
            assertThat(f.survivalHours()).isEqualTo(720);
        }
    }

    @Property(tries = 2000)
    void moreCashNeverLowersLcrOrSurvival(@ForAll("amounts") long cash, @ForAll("amounts") long extra,
                                          @ForAll("amounts") long l1, @ForAll("amounts") long l2a,
                                          @ForAll("amounts") long loans, @ForAll("amounts") long ins,
                                          @ForAll("amounts") long unins, @ForAll boolean cb) {
        LiquidityFigures a = LiquidityCalculator.compute(in(cash, l1, l2a, loans, 0, ins, unins, cb, false));
        LiquidityFigures b = LiquidityCalculator.compute(in(cash + extra, l1, l2a, loans, 0, ins, unins, cb, false));
        assertThat(b.hqlaAfterHaircut()).isGreaterThanOrEqualTo(a.hqlaAfterHaircut());
        if (a.lcr() != null) {
            assertThat(b.lcr()).isGreaterThanOrEqualTo(a.lcr());
        }
        assertThat(b.survivalHours()).isGreaterThanOrEqualTo(a.survivalHours());
    }

    @Property(tries = 2000)
    void moreUninsuredNeverRaisesSurvivalOrOutflowsShrink(@ForAll("amounts") long cash, @ForAll("amounts") long l1,
                                                          @ForAll("amounts") long l2a, @ForAll("amounts") long loans,
                                                          @ForAll("amounts") long ins, @ForAll("amounts") long unins,
                                                          @ForAll("amounts") long extra, @ForAll boolean cb) {
        LiquidityFigures a = LiquidityCalculator.compute(in(cash, l1, l2a, loans, 0, ins, unins, cb, false));
        LiquidityFigures b = LiquidityCalculator.compute(in(cash, l1, l2a, loans, 0, ins, unins + extra, cb, false));
        assertThat(b.netOutflows30d()).isGreaterThanOrEqualTo(a.netOutflows30d());
        assertThat(b.survivalHours()).isLessThanOrEqualTo(a.survivalHours());
        if (a.lcr() != null && b.lcr() != null) {
            assertThat(b.lcr()).isLessThanOrEqualTo(a.lcr());
        }
    }

    @Property(tries = 2000)
    void moreHqlaNeverLowersLcrOrSurvival(@ForAll("amounts") long l1, @ForAll("amounts") long extra,
                                          @ForAll("amounts") long l2a, @ForAll("amounts") long cash,
                                          @ForAll("amounts") long loans, @ForAll("amounts") long unins,
                                          @ForAll boolean cb) {
        LiquidityFigures a = LiquidityCalculator.compute(in(cash, l1, l2a, loans, 0, 0, unins, cb, false));
        LiquidityFigures b = LiquidityCalculator.compute(in(cash, l1 + extra, l2a, loans, 0, 0, unins, cb, false));
        if (a.lcr() != null) {
            assertThat(b.lcr()).isGreaterThanOrEqualTo(a.lcr());
        }
        assertThat(b.survivalHours()).isGreaterThanOrEqualTo(a.survivalHours());
    }

    /** At the default 1% penalty the CB net capacity exceeds the fire-sale proceeds it encumbers (loans >= 1000). */
    @Property(tries = 2000)
    void turningCbLeverOnNeverLowersSurvival(@ForAll("amounts") long cash, @ForAll("amounts") long l1,
                                             @ForAll("amounts") long l2a, @ForAll("bigLoans") long loans,
                                             @ForAll("amounts") long ins, @ForAll("amounts") long unins) {
        LiquidityFigures off = LiquidityCalculator.compute(in(cash, l1, l2a, loans, 0, ins, unins, false, false));
        LiquidityFigures on = LiquidityCalculator.compute(in(cash, l1, l2a, loans, 0, ins, unins, true, false));
        assertThat(on.survivalHours()).isGreaterThanOrEqualTo(off.survivalHours());
        assertThat(on.lcr()).isEqualTo(off.lcr());
    }
}
