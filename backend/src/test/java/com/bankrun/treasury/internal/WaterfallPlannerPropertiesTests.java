package com.bankrun.treasury.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.ledger.AccountType;
import com.bankrun.treasury.internal.PlannedEntry.Leg;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.EnumMap;
import java.util.Map;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

class WaterfallPlannerPropertiesTests {

    private static final long MAX = 1_000_000_000_000L;

    @Provide
    Arbitrary<Long> amounts() {
        return Arbitraries.frequencyOf(
                net.jqwik.api.Tuple.of(3, Arbitraries.longs().between(0, MAX)),
                net.jqwik.api.Tuple.of(3, Arbitraries.longs().between(0, 10_000)),
                net.jqwik.api.Tuple.of(1, Arbitraries.of(0L, 1L, 2L)));
    }

    @Provide
    Arbitrary<String> discounts() {
        return Arbitraries.of("0.000000", "0.050000", "0.300000", "0.500000", "0.900000");
    }

    @Provide
    Arbitrary<String> penalties() {
        return Arbitraries.of("0.000000", "0.010000", "0.050000", "0.250000", "0.500000");
    }

    @Provide
    Arbitrary<String> haircuts() {
        return Arbitraries.of("0.000000", "0.250000", "0.500000");
    }

    @Property(tries = 2000)
    void planInvariants(@ForAll("amounts") long need, @ForAll("amounts") long l1, @ForAll("amounts") long l2a,
                        @ForAll("amounts") long loans, @ForAll @net.jqwik.api.constraints.IntRange(min = 0, max = 100) int cbFillPct,
                        @ForAll boolean cbEnabled, @ForAll("penalties") String penalty,
                        @ForAll("discounts") String d1, @ForAll("discounts") String d2, @ForAll("discounts") String d3,
                        @ForAll("haircuts") String cbHaircut) {
        BigDecimal factor = BigDecimal.ONE.subtract(RoundingPolicy.rate(cbHaircut));
        long maxCb = RoundingPolicy.floorMinor(RoundingPolicy.times(loans, factor));
        long cbOut = maxCb / 100 * cbFillPct + (maxCb % 100) * cbFillPct / 100;
        assertThat(cbOut).isLessThanOrEqualTo(maxCb);

        WaterfallInput in = new WaterfallInput(need, l1, l2a, loans, cbOut, cbEnabled, RoundingPolicy.rate(penalty),
                RoundingPolicy.rate(d1), RoundingPolicy.rate(d2), RoundingPolicy.rate(d3), RoundingPolicy.rate(cbHaircut));
        WaterfallPlan plan = WaterfallPlanner.plan(in);

        Map<AccountType, Long> net = new EnumMap<>(AccountType.class);
        for (PlannedEntry e : plan.entries()) {
            assertThat(e.legs()).isNotEmpty();
            long sum = 0;
            for (Leg leg : e.legs()) {
                assertThat(leg.amountMinor()).isNotZero();
                sum += leg.amountMinor();
                net.merge(leg.account(), leg.amountMinor(), Long::sum);
            }
            assertThat(sum).isZero();
        }
        long cash = net.getOrDefault(AccountType.CASH_RESERVE, 0L);
        // no asset is debited beyond what is available
        assertThat(-net.getOrDefault(AccountType.HQLA_L1, 0L)).isLessThanOrEqualTo(l1);
        assertThat(-net.getOrDefault(AccountType.HQLA_L2A, 0L)).isLessThanOrEqualTo(l2a);
        assertThat(-net.getOrDefault(AccountType.LOANS, 0L)).isLessThanOrEqualTo(loans);
        long cbIncrease = -net.getOrDefault(AccountType.CB_BORROWING, 0L);
        if (!cbEnabled) {
            assertThat(cbIncrease).isZero();
        }
        assertThat(plan.cbOutstandingAfterMinor()).isEqualTo(cbOut + cbIncrease);
        assertThat(plan.cbOutstandingAfterMinor()).isLessThanOrEqualTo(maxCb);

        // cash accounting
        assertThat(plan.raisedMinor()).isEqualTo(cash);
        assertThat(plan.raisedMinor()).isLessThanOrEqualTo(need);
        assertThat(plan.remainingMinor()).isEqualTo(need - plan.raisedMinor());
        if (plan.covers()) {
            assertThat(plan.raisedMinor()).isGreaterThanOrEqualTo(need);
            assertThat(plan.raisedMinor() - need).isZero();
        }
        // losses
        assertThat(plan.realizedLossMinor()).isGreaterThanOrEqualTo(0);
        assertThat(plan.realizedLossMinor()).isEqualTo(net.getOrDefault(AccountType.FIRE_SALE_LOSS, 0L));

        // encumbered collateral never exceeds the loans left
        long loansAfter = loans + net.getOrDefault(AccountType.LOANS, 0L);
        long cbAfter = plan.cbOutstandingAfterMinor();
        long encumbered = cbAfter == 0 ? 0 : RoundingPolicy.ceilMinor(
                BigDecimal.valueOf(cbAfter).divide(factor, 0, RoundingMode.CEILING));
        assertThat(encumbered).isLessThanOrEqualTo(loansAfter);
    }

    @Property(tries = 500)
    void aZeroNeedPlansNothing(@ForAll("amounts") long l1, @ForAll("amounts") long loans) {
        WaterfallInput in = new WaterfallInput(0, l1, 0, loans, 0, true, RoundingPolicy.rate("0.010000"),
                RoundingPolicy.rate("0.000000"), RoundingPolicy.rate("0.050000"), RoundingPolicy.rate("0.300000"),
                RoundingPolicy.rate("0.250000"));
        WaterfallPlan plan = WaterfallPlanner.plan(in);
        assertThat(plan.entries()).isEmpty();
        assertThat(plan.covers()).isTrue();
    }
}
