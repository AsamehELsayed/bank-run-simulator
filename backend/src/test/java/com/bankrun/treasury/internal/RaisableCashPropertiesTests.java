package com.bankrun.treasury.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;

/** {@code raisableCash} is conservative: any need up to it is covered by the planner (M3 plan D4). Pure planner. */
class RaisableCashPropertiesTests {

	private static final long MAX = 1_000_000_000_000L;

	@Provide
	Arbitrary<Long> amounts() {
		return Arbitraries.oneOf(Arbitraries.longs().between(0, MAX), Arbitraries.longs().between(0, 10_000),
				Arbitraries.of(0L, 1L, 2L, 3L));
	}

	/** Any scale-6 rate in [0, max], with the small and round values over-represented. */
	private static Arbitrary<BigDecimal> rates(long maxMillionths) {
		return Arbitraries.oneOf(Arbitraries.longs().between(0, maxMillionths),
				Arbitraries.of(0L, 1L, 10_000L, 50_000L, 250_000L, 300_000L))
				.map(millionths -> BigDecimal.valueOf(millionths, 6));
	}

	@Provide
	Arbitrary<BigDecimal> anyRate() {
		return rates(999_999);
	}

	/** Discounts stop at 0.99: below that, ceil(need / (1 - d)) stays far inside a long. */
	@Provide
	Arbitrary<BigDecimal> discount() {
		return rates(990_000);
	}

	private static WaterfallInput sheet(long need, long l1, long l2a, long loans, long cbOut, boolean cbEnabled,
			BigDecimal penalty, BigDecimal d1, BigDecimal d2, BigDecimal d3, BigDecimal haircut) {
		return new WaterfallInput(need, l1, l2a, loans, cbOut, cbEnabled, penalty, d1, d2, d3, haircut);
	}

	@Property(tries = 5000)
	void everyNeedUpToRaisableIsCovered(@ForAll("amounts") long l1, @ForAll("amounts") long l2a,
			@ForAll("amounts") long loans, @ForAll @IntRange(min = 0, max = 100) int cbFillPct,
			@ForAll boolean cbEnabled, @ForAll("anyRate") BigDecimal penalty, @ForAll("discount") BigDecimal d1,
			@ForAll("discount") BigDecimal d2, @ForAll("discount") BigDecimal d3,
			@ForAll("discount") BigDecimal haircut, @ForAll @LongRange(min = 0, max = MAX) long pick,
			@ForAll @IntRange(min = 0, max = 3) int below) {
		long maxCb = RoundingPolicy.floorMinor(RoundingPolicy.times(loans, BigDecimal.ONE.subtract(haircut)));
		long cbOut = maxCb / 100 * cbFillPct + (maxCb % 100) * cbFillPct / 100;

		long raisable = TreasuryLiquidityPort
				.raisable(sheet(0, l1, l2a, loans, cbOut, cbEnabled, penalty, d1, d2, d3, haircut));

		assertThat(raisable).isBetween(0L, l1 + l2a + loans);
		// the boundary, just under it, and an arbitrary smaller need
		for (long need : new long[] {raisable, Math.max(0, raisable - below), raisable == 0 ? 0 : pick % raisable,
				Math.min(raisable, below)}) {
			WaterfallPlan plan = WaterfallPlanner
					.plan(sheet(need, l1, l2a, loans, cbOut, cbEnabled, penalty, d1, d2, d3, haircut));
			assertThat(plan.covers()).as("need %d of raisable %d", need, raisable).isTrue();
		}
	}
}
