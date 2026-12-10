package com.bankrun.treasury;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.List;
import java.util.UUID;

/**
 * Test helper: hand-computed scenarios of the M2 plan as {@link CreateBankCommand}s with fresh unique keys. Every
 * call creates new data (the ledger is append-only), so tests isolate themselves with a new bank each time.
 */
public final class TreasuryFixtures {

	private static final Currency EGP = Currency.getInstance("EGP");

	private final TreasuryService treasury;

	public TreasuryFixtures(TreasuryService treasury) {
		this.treasury = treasury;
	}

	public static String uniqueKey() {
		return UUID.randomUUID().toString();
	}

	/** Cash 1000, L1 2000, L2A 4000, loans 10000, deposits [500, 4500, 10000], cap 1000, CB on, penalty 0.01. Equity 2000. */
	public static CreateBankCommand scenarioA() {
		return command("Scenario A " + uniqueKey(), 1000, 2000, 4000, 10000, List.of(500L, 4500L, 10000L), 1000, true);
	}

	/** Same assets as A, deposits [9000, 7500], CB off. Equity 500. */
	public static CreateBankCommand scenarioB() {
		return command("Scenario B " + uniqueKey(), 1000, 2000, 4000, 10000, List.of(9000L, 7500L), 1000, false);
	}

	/** Cash 1000, L1 2000, nothing else, deposits [2500]. Equity 500. */
	public static CreateBankCommand scenarioE() {
		return command("Scenario E " + uniqueKey(), 1000, 2000, 0, 0, List.of(2500L), 1000, true);
	}

	public static CreateBankCommand command(String name, long cash, long l1, long l2a, long loans, List<Long> deposits,
			long cap, boolean cbEnabled) {
		return new CreateBankCommand(name, EGP, cash, l1, l2a, loans, deposits, cap, cbEnabled,
				new BigDecimal("0.010000"), uniqueKey());
	}

	public static CreateBankCommand withKey(CreateBankCommand c, String key) {
		return new CreateBankCommand(c.name(), c.currency(), c.cashMinor(), c.hqlaL1Minor(), c.hqlaL2aMinor(),
				c.loansMinor(), c.depositsMinor(), c.depositInsuranceCapMinor(), c.centralBankFacilityEnabled(),
				c.cbPenaltyRate(), key);
	}

	public CreatedBank newManagedBank(CreateBankCommand command) {
		return treasury.createBank(command);
	}
}
