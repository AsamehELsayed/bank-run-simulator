package com.bankrun.simulation.internal.scenario;

import java.math.BigDecimal;
import java.util.List;

/**
 * Immutable scenario parameters (schemaVersion 1). Money is in minor units, rates are scale-6
 * {@link BigDecimal}s. Components documented as optional may be {@code null}. Instances built by
 * {@link ScenarioJson} are validated.
 */
public record ScenarioParams(
		int schemaVersion,
		String code,
		String name,
		String description,
		long defaultSeed,
		int customers,
		int durationHours,
		int tickMinutes,
		String currency,
		BalanceSheet balanceSheet,
		Behaviour behaviour,
		Policy policy) {

	/** Assets as ratios of total deposits. */
	public record BalanceSheet(BigDecimal cashRatio, BigDecimal hqlaL1Ratio, BigDecimal hqlaL2aRatio,
			BigDecimal loansRatio) {}

	public record Behaviour(BigDecimal baseRatePerHour, List<Shock> shocks, BigDecimal contagionPerHour,
			int contagionWindowHours, BigDecimal uninsuredPenaltyPerHour, SegmentMultiplier segmentMultiplier,
			WithdrawFraction withdrawFraction) {

		public Behaviour {
			shocks = List.copyOf(shocks);
		}
	}

	public record Shock(int atHour, BigDecimal peakPerHour, int decayHours) {}

	public record SegmentMultiplier(BigDecimal retail, BigDecimal sme, BigDecimal corporate) {}

	public record WithdrawFraction(BigDecimal min, BigDecimal max) {}

	public record Policy(long depositInsuranceCapMinor, CentralBankFacility centralBankFacility,
			Long withdrawalLimitPerDayMinor, WithdrawalGate withdrawalGate, DepositRateRaise depositRateRaise) {}

	/** {@code toggleAtHour} is optional. */
	public record CentralBankFacility(boolean enabled, BigDecimal penaltyRate, Integer toggleAtHour) {}

	/** All components are optional. */
	public record WithdrawalGate(Integer closeAtHour, BigDecimal closeWhenLcrBelow, Integer reopenAfterHours) {}

	/** {@code atHour} is optional. */
	public record DepositRateRaise(Integer atHour, int bps, BigDecimal reliefPerHourPerBp) {}
}
