package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.common.Money;
import com.bankrun.ledger.internal.WithdrawalDecision;
import com.bankrun.ledger.internal.WithdrawalDecision.Outcome;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.LongRange;
import net.jqwik.api.constraints.Size;

/** Pure properties of {@link WithdrawalDecision}; no Spring, no database. */
class WithdrawalDecisionPropertiesTests {

	private static final long HUGE_RESERVE = Long.MAX_VALUE / 2;

	private static Money egp(long minor) {
		return Money.of(minor, "EGP");
	}

	@Property
	void foldingDecisionsNeverGoesNegativeAndRejectsIffAmountExceedsBalance(
			@ForAll @LongRange(min = 0, max = 1_000_000_000_000L) long initial,
			@ForAll @Size(max = 200) List<@LongRange(min = 1, max = 1_000_000_000L) Long> amounts) {
		long balance = initial;
		long approvedSum = 0;
		for (long amount : amounts) {
			Outcome outcome = WithdrawalDecision.decide(egp(balance), egp(HUGE_RESERVE), egp(amount));
			assertThat(outcome == Outcome.REJECT_INSUFFICIENT_FUNDS).isEqualTo(amount > balance);
			if (outcome == Outcome.APPROVE) {
				balance -= amount;
				approvedSum += amount;
			}
			else {
				assertThat(outcome).isEqualTo(Outcome.REJECT_INSUFFICIENT_FUNDS);
			}
			assertThat(balance).isGreaterThanOrEqualTo(0);
		}
		assertThat(balance).isEqualTo(initial - approvedSum);
	}

	@Property
	void liquidityShortfallIffCustomerCoversButReserveDoesNot(
			@ForAll @LongRange(min = 0, max = 1_000_000_000_000L) long customer,
			@ForAll @LongRange(min = 0, max = 1_000_000_000_000L) long reserve,
			@ForAll @LongRange(min = 1, max = 1_000_000_000_000L) long amount) {
		Outcome outcome = WithdrawalDecision.decide(egp(customer), egp(reserve), egp(amount));

		assertThat(outcome == Outcome.LIQUIDITY_SHORTFALL).isEqualTo(customer >= amount && reserve < amount);
		assertThat(outcome == Outcome.REJECT_INSUFFICIENT_FUNDS).isEqualTo(customer < amount);
		assertThat(outcome == Outcome.APPROVE).isEqualTo(customer >= amount && reserve >= amount);
	}
}
