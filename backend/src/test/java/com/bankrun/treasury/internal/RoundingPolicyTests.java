package com.bankrun.treasury.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class RoundingPolicyTests {

	@Test
	void floorAndCeilingDifferOnFractions() {
		BigDecimal half = new BigDecimal("0.5");
		BigDecimal tiny = new BigDecimal("0.000001");

		assertThat(RoundingPolicy.floorMinor(half)).isZero();
		assertThat(RoundingPolicy.ceilMinor(half)).isEqualTo(1);
		assertThat(RoundingPolicy.floorMinor(tiny)).isZero();
		assertThat(RoundingPolicy.ceilMinor(tiny)).isEqualTo(1);
	}

	@Test
	void wholeValuesAreUnchanged() {
		assertThat(RoundingPolicy.floorMinor(new BigDecimal("22.000000"))).isEqualTo(22);
		assertThat(RoundingPolicy.ceilMinor(new BigDecimal("22.000000"))).isEqualTo(22);
	}

	@Test
	void timesIsExact() {
		assertThat(RoundingPolicy.times(2200, new BigDecimal("0.010000"))).isEqualByComparingTo("22");
		assertThat(RoundingPolicy.ceilMinor(RoundingPolicy.times(725, new BigDecimal("0.010000")))).isEqualTo(8);
		assertThat(RoundingPolicy.floorMinor(RoundingPolicy.times(4000, new BigDecimal("0.950000")))).isEqualTo(3800);
	}

	@Test
	void ratioFloorsAtScaleSix() {
		assertThat(RoundingPolicy.ratio(5000, 3250)).isEqualTo(new BigDecimal("1.538461"));
		assertThat(RoundingPolicy.ratio(166, 5000)).isEqualTo(new BigDecimal("0.033200"));
		assertThat(RoundingPolicy.ratio(1100, 1800)).isEqualTo(new BigDecimal("0.611111"));
		assertThat(RoundingPolicy.ratio(1999999, 2000000)).isEqualTo(new BigDecimal("0.999999"));
	}

	@Test
	void ratioWithZeroDenominatorIsNull() {
		assertThat(RoundingPolicy.ratio(10, 0)).isNull();
		assertThat(RoundingPolicy.ratio(0, 0)).isNull();
	}

	@Test
	void rateParsesToScaleSix() {
		BigDecimal r = RoundingPolicy.rate("0.1");

		assertThat(r).isEqualTo(new BigDecimal("0.100000"));
		assertThat(r.scale()).isEqualTo(6);
		assertThat(RoundingPolicy.rate("0")).isEqualTo(new BigDecimal("0.000000"));
	}

	@Test
	void rateRejectsTooManyDecimalsAndOutOfRange() {
		assertThatThrownBy(() -> RoundingPolicy.rate("0.1234567")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> RoundingPolicy.rate("1.0")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> RoundingPolicy.rate("-0.1")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> RoundingPolicy.rate("abc")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> RoundingPolicy.rate(null)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void constantsAreBuiltFromStrings() {
		assertThat(TreasuryParameters.INSURED_RUNOFF).isEqualTo(new BigDecimal("0.050000"));
		assertThat(TreasuryParameters.UNINSURED_RUNOFF).isEqualTo(new BigDecimal("0.250000"));
		assertThat(TreasuryParameters.STRESS_HORIZON_HOURS).isEqualTo(720);
	}
}
