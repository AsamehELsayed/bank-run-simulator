package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** 1000 truly concurrent withdrawals on one account against a real PostgreSQL. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class WithdrawalConcurrencyTests {

	private static final int TASKS = 1000;
	private static final long CAPITAL = 100_000_000L;
	private static final long FUNDED = 500_000L;

	@Autowired
	private WithdrawalService withdrawals;

	@Autowired
	private LedgerService ledger;

	@Autowired
	private AccountService accounts;

	@Autowired
	private JdbcTemplate jdbc;

	@Test
	@Timeout(120)
	void thousandConcurrentWithdrawalsKeepTheLedgerExact() throws Exception {
		LedgerFixtures fixtures = new LedgerFixtures(accounts);
		BankAccounts bank = fixtures.newBank(CAPITAL, "EGP");
		long customer = fixtures.newFundedCustomer(bank, FUNDED);

		// all randomness is generated before the start gate
		SplittableRandom random = new SplittableRandom(42);
		long[] amounts = new long[TASKS];
		String[] keys = new String[TASKS];
		for (int i = 0; i < TASKS; i++) {
			amounts[i] = 1 + random.nextLong(2000); // [1, 2000]
			keys[i] = UUID.randomUUID().toString();
		}

		CountDownLatch start = new CountDownLatch(1);
		List<Future<WithdrawalResult>> futures = new ArrayList<>();
		long elapsedMs;
		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			for (int i = 0; i < TASKS; i++) {
				final int n = i;
				futures.add(executor.submit(() -> {
					start.await();
					return withdrawals.withdraw(new WithdrawalCommand(customer, Money.of(amounts[n], "EGP"),
							keys[n], "concurrency-test"));
				}));
			}
			long t0 = System.nanoTime();
			start.countDown();
			List<WithdrawalResult> results = new ArrayList<>();
			List<Throwable> errors = new ArrayList<>();
			for (Future<WithdrawalResult> f : futures) {
				try {
					results.add(f.get());
				}
				catch (Exception e) {
					errors.add(e);
				}
			}
			elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
			assertThat(errors).as("unexpected exceptions").isEmpty();
			verify(bank, customer, amounts, keys, results);
		}
		System.out.println("M1_METRIC withdrawals_1000_ms=" + elapsedMs);
	}

	private void verify(BankAccounts bank, long customer, long[] amounts, String[] keys,
			List<WithdrawalResult> results) {
		long settledCount = 0;
		long rejectedCount = 0;
		long settledSum = 0;
		List<Long> rejectedAmounts = new ArrayList<>();
		for (WithdrawalResult r : results) {
			assertThat(r.replayed()).isFalse();
			if (r.status() == WithdrawalStatus.SETTLED) {
				settledCount++;
				settledSum += r.amount().amountMinor();
			}
			else {
				assertThat(r.status()).isEqualTo(WithdrawalStatus.REJECTED);
				rejectedCount++;
				rejectedAmounts.add(r.amount().amountMinor());
			}
		}
		long finalBalance = ledger.balanceOf(customer).balance().amountMinor();

		assertThat(results).hasSize(TASKS);
		assertThat(settledCount + rejectedCount).isEqualTo(TASKS);
		assertThat(rejectedCount).as("at least one rejection").isGreaterThan(0);
		assertThat(finalBalance).isEqualTo(FUNDED - settledSum).isGreaterThanOrEqualTo(0);
		// balances only decrease, so each rejected amount exceeded the balance at decision time >= final balance
		assertThat(rejectedAmounts).allSatisfy(a -> assertThat(a).isGreaterThan(finalBalance));

		assertThat(jdbc.queryForObject(
				"SELECT COUNT(*) FROM journal_entry WHERE bank_id = ? AND kind = 'WITHDRAWAL'", Long.class,
				bank.bankId())).isEqualTo(settledCount);
		assertThat(jdbc.queryForObject("""
				SELECT COUNT(*) FROM posting p JOIN journal_entry e ON e.id = p.entry_id
				WHERE e.bank_id = ? AND e.kind = 'WITHDRAWAL'""", Long.class, bank.bankId()))
				.isEqualTo(2 * settledCount);

		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM withdrawal_request WHERE account_id = ?", Long.class,
				customer)).isEqualTo((long) TASKS);
		List<String> storedKeys = jdbc.queryForList(
				"SELECT idempotency_key FROM withdrawal_request WHERE account_id = ?", String.class, customer);
		Set<String> distinct = new HashSet<>(storedKeys);
		assertThat(distinct).hasSize(TASKS).containsExactlyInAnyOrder(keys);

		assertThat(ledger.balanceOf(bank.cashReserveAccountId()).balance().amountMinor())
				.isEqualTo(CAPITAL + FUNDED - settledSum);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}
}
