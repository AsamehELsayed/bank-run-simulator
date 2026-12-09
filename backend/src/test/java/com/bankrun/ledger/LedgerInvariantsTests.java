package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** Seeded random operation sequences checked against an in-test long model and SQL invariants. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LedgerInvariantsTests {

	private static final int CUSTOMERS = 5;
	private static final int OPS = 200;
	private static final long CAPITAL = 1_000_000_000L;

	@Autowired
	private WithdrawalService withdrawals;

	@Autowired
	private LedgerService ledger;

	@Autowired
	private AccountService accounts;

	@Autowired
	private JdbcTemplate jdbc;

	private record Issued(String key, int customer, long amount, WithdrawalResult first) {}

	private static Money egp(long minor) {
		return Money.of(minor, "EGP");
	}

	private static WithdrawalResult ignoringReplayed(WithdrawalResult r) {
		return r.withReplayed(false);
	}

	@Test
	@Timeout(300)
	void randomOperationSequencesPreserveEveryInvariant() {
		for (int seed = 1; seed <= 20; seed++) {
			runSeed(seed);
		}
	}

	private void runSeed(int seed) {
		SplittableRandom random = new SplittableRandom(seed);
		BankAccounts bank = accounts.openBank("invariants-" + seed + "-" + UUID.randomUUID(), egp(CAPITAL),
				UUID.randomUUID().toString());
		long[] customerIds = new long[CUSTOMERS];
		long[] model = new long[CUSTOMERS];
		long reserveModel = CAPITAL;
		for (int c = 0; c < CUSTOMERS; c++) {
			customerIds[c] = accounts.openCustomerDepositAccount(bank.bankId(), null);
		}
		List<Issued> issued = new ArrayList<>();

		for (int op = 0; op < OPS; op++) {
			int c = random.nextInt(CUSTOMERS);
			int dice = random.nextInt(100);
			if (dice < 25) {
				long amount = 1 + random.nextLong(5000);
				accounts.deposit(customerIds[c], egp(amount), UUID.randomUUID().toString());
				model[c] += amount;
				reserveModel += amount;
			}
			else if (dice < 65) {
				boolean overBalance = random.nextInt(4) == 0;
				long amount = overBalance ? model[c] + 1 + random.nextLong(1000)
						: 1 + random.nextLong(Math.max(1L, model[c]));
				String key = UUID.randomUUID().toString();
				WithdrawalResult r = withdrawals.withdraw(
						new WithdrawalCommand(customerIds[c], egp(amount), key, "invariants-test"));
				assertThat(r.replayed()).isFalse();
				if (amount <= model[c]) {
					assertThat(r.status()).as("seed %d op %d", seed, op).isEqualTo(WithdrawalStatus.SETTLED);
					model[c] -= amount;
					reserveModel -= amount;
					assertThat(r.balanceAfter().amountMinor()).isEqualTo(model[c]);
				}
				else {
					assertThat(r.status()).as("seed %d op %d", seed, op).isEqualTo(WithdrawalStatus.REJECTED);
				}
				issued.add(new Issued(key, c, amount, r));
			}
			else if (dice < 85) {
				if (issued.isEmpty()) {
					continue;
				}
				Issued prior = issued.get(random.nextInt(issued.size()));
				WithdrawalResult again = withdrawals.withdraw(new WithdrawalCommand(customerIds[prior.customer()],
						egp(prior.amount()), prior.key(), "invariants-test"));
				assertThat(again.replayed()).isTrue();
				assertThat(ignoringReplayed(again)).isEqualTo(ignoringReplayed(prior.first()));
			}
			else {
				if (issued.isEmpty()) {
					continue;
				}
				Issued prior = issued.get(random.nextInt(issued.size()));
				assertThatThrownBy(() -> withdrawals.withdraw(new WithdrawalCommand(customerIds[prior.customer()],
						egp(prior.amount() + 1), prior.key(), "invariants-test")))
						.isInstanceOf(IdempotencyKeyReusedException.class);
			}
		}

		assertThat(jdbc.queryForObject("""
				SELECT COUNT(*) FROM (
				  SELECT e.id FROM journal_entry e JOIN posting p ON p.entry_id = e.id
				  WHERE e.bank_id = ? GROUP BY e.id HAVING SUM(p.amount_minor) <> 0) bad""", Long.class,
				bank.bankId())).as("seed %d unbalanced entries", seed).isZero();
		assertThat(jdbc.queryForObject("""
				SELECT COALESCE(SUM(p.amount_minor), 0) FROM posting p JOIN journal_entry e ON e.id = p.entry_id
				WHERE e.bank_id = ?""", Long.class, bank.bankId())).isZero();
		ReconciliationReport report = ledger.reconcile(bank.bankId());
		assertThat(report.trialBalanceMinor()).isZero();
		assertThat(report.clean()).as("seed %d reconcile %s", seed, report).isTrue();
		assertThat(jdbc.queryForObject("""
				SELECT COUNT(*) FROM account_balance ab JOIN account a ON a.id = ab.account_id
				WHERE a.bank_id = ? AND a.type = 'CUSTOMER_DEPOSIT' AND ab.balance_minor < 0""", Long.class,
				bank.bankId())).isZero();
		IntStream.range(0, CUSTOMERS).forEach(c -> assertThat(ledger.balanceOf(customerIds[c]).balance()
				.amountMinor()).as("seed %d customer %d", seed, c).isEqualTo(model[c]));
		assertThat(ledger.balanceOf(bank.cashReserveAccountId()).balance().amountMinor()).isEqualTo(reserveModel);
	}
}
