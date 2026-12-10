package com.bankrun.treasury;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import com.bankrun.ledger.AccountService;
import com.bankrun.ledger.AccountType;
import com.bankrun.ledger.BalanceSheet;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.RejectReason;
import com.bankrun.ledger.WithdrawalCommand;
import com.bankrun.ledger.WithdrawalResult;
import com.bankrun.ledger.WithdrawalService;
import com.bankrun.ledger.WithdrawalStatus;
import com.bankrun.treasury.internal.PlannedEntry;
import com.bankrun.treasury.internal.WaterfallInput;
import com.bankrun.treasury.internal.WaterfallPlan;
import com.bankrun.treasury.internal.WaterfallPlanner;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Invariant 2 (assets = liabilities + net equity) against real PostgreSQL after long seeded random operation
 * sequences on treasury-managed banks. A pure long model (driven by the real {@link WaterfallPlanner}) predicts every
 * outcome, balance and status; the database must agree after every single operation.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class BalanceSheetInvariantsTests {

	private static final int SEEDS = 10;
	private static final int DEPOSITS = 8;
	private static final int OPS = 150;

	private static final BigDecimal PENALTY = new BigDecimal("0.010000");
	private static final BigDecimal L1_DISCOUNT = new BigDecimal("0.000000");
	private static final BigDecimal L2A_DISCOUNT = new BigDecimal("0.050000");
	private static final BigDecimal LOANS_DISCOUNT = new BigDecimal("0.300000");
	private static final BigDecimal LOANS_CB_HAIRCUT = new BigDecimal("0.250000");

	@Autowired
	private TreasuryService treasury;

	@Autowired
	private WithdrawalService withdrawals;

	@Autowired
	private AccountService accounts;

	@Autowired
	private LedgerService ledger;

	@Autowired
	private JdbcTemplate jdbc;

	private record Issued(String key, int customer, long amount, WithdrawalResult first) {}

	/** Coverage counters across all seeds, so the test proves the interesting paths were really exercised. */
	private static final class Coverage {
		int settled;
		int settledViaWaterfall;
		int insufficientFunds;
		int illiquid;
		int insolvent;
		int rejectedAfterFailure;
		int replays;
		int deposits;
		int toggles;
		int cbOffBanks;
		int cbOnBanks;
		int banksFailed;
	}

	private static Money egp(long minor) {
		return Money.of(minor, "EGP");
	}

	@Test
	@Timeout(600)
	void randomSequencesOnManagedBanksPreserveInvariantTwo() {
		Coverage cov = new Coverage();
		for (int seed = 1; seed <= SEEDS; seed++) {
			runSeed(seed, cov);
		}
		String summary = "coverage " + cov.settled + " settled (" + cov.settledViaWaterfall + " via waterfall), "
				+ cov.insufficientFunds + " insufficient, " + cov.illiquid + " illiquid, " + cov.insolvent
				+ " insolvent, " + cov.rejectedAfterFailure + " rejected-after-failure, " + cov.replays + " replays, "
				+ cov.deposits + " deposits, " + cov.toggles + " toggles";
		System.out.println("M2_METRIC invariants_" + summary);
		assertThat(cov.settled).as(summary).isPositive();
		assertThat(cov.settledViaWaterfall).as(summary).isPositive();
		assertThat(cov.insufficientFunds).as(summary).isPositive();
		assertThat(cov.illiquid).as(summary).isPositive();
		assertThat(cov.insolvent).as(summary).isPositive();
		assertThat(cov.rejectedAfterFailure).as(summary).isPositive();
		assertThat(cov.replays).as(summary).isPositive();
		assertThat(cov.deposits).as(summary).isPositive();
		assertThat(cov.cbOnBanks).as(summary).isPositive();
		assertThat(cov.cbOffBanks).as(summary).isPositive();
	}

	private void runSeed(int seed, Coverage cov) {
		SplittableRandom random = new SplittableRandom(seed);
		String ctx = "seed=" + seed;

		long cash = 2_000 + random.nextLong(8_000);
		long l1 = 5_000 + random.nextLong(30_000);
		long l2a = 5_000 + random.nextLong(40_000);
		long loans = 50_000 + random.nextLong(200_000);
		long assets = cash + l1 + l2a + loans;
		// deposits sum to 85%..99% of assets, so equity is positive but thin enough for solvency failures
		long targetDeposits = assets * (85 + random.nextLong(15)) / 100;
		long[] initial = new long[DEPOSITS];
		long remaining = targetDeposits;
		for (int i = 0; i < DEPOSITS; i++) {
			long share = (i == DEPOSITS - 1) ? remaining : Math.max(1, Math.min(remaining - (DEPOSITS - 1 - i),
					targetDeposits / DEPOSITS / 2 + random.nextLong(Math.max(1, targetDeposits / DEPOSITS))));
			initial[i] = share;
			remaining -= share;
		}
		List<Long> depositList = new ArrayList<>();
		for (long d : initial) {
			depositList.add(d);
		}
		boolean cbOn = seed % 2 == 1;
		if (cbOn) {
			cov.cbOnBanks++;
		}
		else {
			cov.cbOffBanks++;
		}

		CreatedBank bank = treasury.createBank(
				TreasuryFixtures.command("inv-" + seed + "-" + UUID.randomUUID(), cash, l1, l2a, loans, depositList,
						1_000, cbOn));
		long bankId = bank.bankId();
		ctx += " bank=" + bankId;

		// ---- the pure model
		Map<AccountType, Long> m = new EnumMap<>(AccountType.class);
		for (AccountType t : AccountType.values()) {
			m.put(t, 0L);
		}
		m.put(AccountType.CASH_RESERVE, cash);
		m.put(AccountType.HQLA_L1, l1);
		m.put(AccountType.HQLA_L2A, l2a);
		m.put(AccountType.LOANS, loans);
		m.put(AccountType.CUSTOMER_DEPOSIT, targetDeposits);
		m.put(AccountType.EQUITY, assets - targetDeposits);
		long[] bal = initial.clone();
		boolean cbEnabled = cbOn;
		boolean failed = false;
		FailureReason failureReason = null;

		List<Issued> issued = new ArrayList<>();
		check(ctx + " op=initial", bank, m, bal, failed, failureReason);

		for (int op = 1; op <= OPS; op++) {
			String where = ctx + " op=" + op;
			int roll = random.nextInt(100);
			if (roll < 62) {
				// ---- withdrawal (sometimes above the customer's balance)
				int c = random.nextInt(DEPOSITS);
				long amount;
				int kind = random.nextInt(100);
				if (kind < 70 && bal[c] > 0) {
					amount = 1 + random.nextLong(bal[c]);
				}
				else if (kind < 85) {
					amount = bal[c] + 1 + random.nextLong(5_000);
				}
				else {
					amount = 1 + random.nextLong(Math.max(1, bal[c]));
				}
				String key = "inv-" + seed + "-" + op + "-" + UUID.randomUUID();
				WithdrawalResult r = withdrawals.withdraw(new WithdrawalCommand(bank.depositAccountIds().get(c),
						egp(amount), key, "invariants"));
				assertThat(r.replayed()).as(where).isFalse();
				issued.add(new Issued(key, c, amount, r));

				if (failed) {
					assertThat(r.status()).as(where + " withdrawal after failure").isEqualTo(WithdrawalStatus.REJECTED);
					assertThat(r.rejectReason()).as(where).isEqualTo(RejectReason.BANK_FAILED);
					cov.rejectedAfterFailure++;
				}
				else if (amount > bal[c]) {
					assertThat(r.status()).as(where).isEqualTo(WithdrawalStatus.REJECTED);
					assertThat(r.rejectReason()).as(where).isEqualTo(RejectReason.INSUFFICIENT_FUNDS);
					cov.insufficientFunds++;
				}
				else {
					long cashNow = m.get(AccountType.CASH_RESERVE);
					if (amount <= cashNow) {
						applyWithdrawal(m, bal, c, amount);
						assertThat(r.status()).as(where).isEqualTo(WithdrawalStatus.SETTLED);
						cov.settled++;
					}
					else {
						WaterfallPlan plan = WaterfallPlanner.plan(new WaterfallInput(amount - cashNow,
								m.get(AccountType.HQLA_L1), m.get(AccountType.HQLA_L2A), m.get(AccountType.LOANS),
								m.get(AccountType.CB_BORROWING), cbEnabled, PENALTY, L1_DISCOUNT, L2A_DISCOUNT,
								LOANS_DISCOUNT, LOANS_CB_HAIRCUT));
						if (!plan.covers()) {
							assertThat(r.status()).as(where + " ILLIQUID").isEqualTo(WithdrawalStatus.REJECTED);
							assertThat(r.rejectReason()).as(where).isEqualTo(RejectReason.BANK_FAILED);
							failed = true;
							failureReason = FailureReason.ILLIQUID;
							cov.illiquid++;
							cov.banksFailed++;
						}
						else {
							for (PlannedEntry e : plan.entries()) {
								for (PlannedEntry.Leg leg : e.legs()) {
									m.merge(leg.account(), leg.amountMinor() * leg.account().normalSign(), Long::sum);
								}
							}
							applyWithdrawal(m, bal, c, amount);
							assertThat(r.status()).as(where + " covered by waterfall")
									.isEqualTo(WithdrawalStatus.SETTLED);
							cov.settled++;
							cov.settledViaWaterfall++;
							long net = m.get(AccountType.EQUITY) - m.get(AccountType.FIRE_SALE_LOSS)
									- m.get(AccountType.CB_PENALTY_EXPENSE);
							if (net <= 0) {
								failed = true;
								failureReason = FailureReason.INSOLVENT;
								cov.insolvent++;
								cov.banksFailed++;
							}
						}
					}
				}
			}
			else if (roll < 77) {
				// ---- deposit
				int c = random.nextInt(DEPOSITS);
				long amount = 1 + random.nextLong(20_000);
				accounts.deposit(bank.depositAccountIds().get(c), egp(amount),
						"inv-dep-" + seed + "-" + op + "-" + UUID.randomUUID());
				bal[c] += amount;
				m.merge(AccountType.CUSTOMER_DEPOSIT, amount, Long::sum);
				m.merge(AccountType.CASH_RESERVE, amount, Long::sum);
				cov.deposits++;
			}
			else if (roll < 92 && !issued.isEmpty()) {
				// ---- replay of an earlier request: same result, no state change, nothing sold again
				Issued old = issued.get(random.nextInt(issued.size()));
				WithdrawalResult again = withdrawals.withdraw(new WithdrawalCommand(
						bank.depositAccountIds().get(old.customer()), egp(old.amount()), old.key(), "invariants"));
				assertThat(again.replayed()).as(where + " replay").isTrue();
				assertThat(again.withReplayed(false)).as(where + " replay identical").isEqualTo(old.first());
				cov.replays++;
			}
			else {
				// ---- toggle the central-bank facility lever
				cbEnabled = !cbEnabled;
				treasury.setCentralBankFacility(bankId, cbEnabled);
				cov.toggles++;
			}
			check(where, bank, m, bal, failed, failureReason);
		}
	}

	private static void applyWithdrawal(Map<AccountType, Long> m, long[] bal, int c, long amount) {
		m.merge(AccountType.CASH_RESERVE, -amount, Long::sum);
		m.merge(AccountType.CUSTOMER_DEPOSIT, -amount, Long::sum);
		bal[c] -= amount;
	}

	private void check(String where, CreatedBank bank, Map<AccountType, Long> m, long[] bal, boolean failed,
			FailureReason failureReason) {
		long bankId = bank.bankId();
		BalanceSheet sheet = ledger.balanceSheet(bankId);
		assertThat(sheet.balanced()).as(where + " invariant 2 (assets = liabilities + net equity)").isTrue();
		assertThat(ledger.reconcile(bankId).clean()).as(where + " reconcile clean").isTrue();

		for (AccountType t : AccountType.values()) {
			assertThat(sheet.total(t).amountMinor()).as(where + " total of " + t + " vs model").isEqualTo(m.get(t));
		}
		long netEquity = m.get(AccountType.EQUITY) - m.get(AccountType.FIRE_SALE_LOSS)
				- m.get(AccountType.CB_PENALTY_EXPENSE);
		assertThat(sheet.equity().amountMinor()).as(where + " net equity").isEqualTo(netEquity);

		for (int i = 0; i < bal.length; i++) {
			assertThat(ledger.balanceOf(bank.depositAccountIds().get(i)).balance().amountMinor())
					.as(where + " customer " + i).isEqualTo(bal[i]).isGreaterThanOrEqualTo(0);
		}
		assertThat(jdbc.queryForObject("""
				SELECT COUNT(*) FROM account_balance ab JOIN account a ON a.id = ab.account_id
				WHERE a.bank_id = ? AND a.type <> 'EQUITY' AND ab.balance_minor < 0""", Long.class, bankId))
				.as(where + " negative non-equity balances").isZero();

		BankStatus status = treasury.status(bankId);
		assertThat(status).as(where + " status vs model")
				.isEqualTo(failed ? BankStatus.FAILED : BankStatus.OPERATING);
		LiquidityReport report = treasury.liquidity(bankId);
		assertThat(report.balanceSheetBalanced()).as(where + " report balanced").isTrue();
		assertThat(report.failureReason()).as(where + " failure reason").isEqualTo(failureReason);
		if (failed) {
			assertThat(report.survivalHorizonHours()).as(where).isZero();
		}
	}
}
