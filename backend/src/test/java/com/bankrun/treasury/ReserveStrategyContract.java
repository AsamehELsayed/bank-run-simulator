package com.bankrun.treasury;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.common.Money;
import com.bankrun.ledger.AccountType;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.RejectReason;
import com.bankrun.ledger.WithdrawalCommand;
import com.bankrun.ledger.WithdrawalResult;
import com.bankrun.ledger.WithdrawalService;
import com.bankrun.ledger.WithdrawalStatus;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** What every reserve strategy (M5) must guarantee on a real PostgreSQL. Subclasses pick the strategy. */
abstract class ReserveStrategyContract {

	private static final int TASKS = 200;

	@Autowired
	private TreasuryService treasury;

	@Autowired
	private WithdrawalService withdrawals;

	@Autowired
	private LedgerService ledger;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private MeterRegistry meters;

	@Autowired
	private PlatformTransactionManager transactions;

	/** 40 customers, 5 requests each of 300 out of 1000: exactly 3 settle per customer, whatever the interleaving. */
	@Test
	@Timeout(180)
	void collidingWithdrawalsNeverDoubleSpend() throws Exception {
		CreatedBank bank = bank(1_000_000, 0, 0, Collections.nCopies(40, 1_000L));
		List<WithdrawalResult> results = fire(bank, 40, 300);

		assertThat(results).filteredOn(r -> r.status() == WithdrawalStatus.SETTLED).hasSize(120);
		assertThat(cash(bank)).isEqualTo(1_000_000 - 120 * 300);
		assertClean(bank);
	}

	/** Cash covers 10 of 200 requests: the waterfall has to run while requests arrive, and every request is paid. */
	@Test
	@Timeout(180)
	void waterfallStillRunsAndCashIsConserved() throws Exception {
		CreatedBank bank = bank(1_000, 20_000, 20_000, Collections.nCopies(TASKS, 1_000L));
		List<WithdrawalResult> results = fire(bank, TASKS, 100);

		assertThat(results).allMatch(r -> r.status() == WithdrawalStatus.SETTLED);
		Long raised = jdbc.queryForObject("""
				SELECT COALESCE(SUM(p.amount_minor), 0) FROM posting p
				JOIN journal_entry e ON e.id = p.entry_id JOIN account a ON a.id = p.account_id
				WHERE e.bank_id = ? AND e.kind IN ('ASSET_SALE','CB_LOAN','FIRE_SALE') AND a.type = 'CASH_RESERVE'""",
				Long.class, bank.bankId());
		assertThat(raised).isPositive();
		assertThat(cash(bank)).isEqualTo(1_000 + raised - TASKS * 100);
		assertClean(bank);
	}

	@Test
	void replayDoesNotPayTwice() {
		CreatedBank bank = bank(10_000, 0, 0, List.of(1_000L));
		WithdrawalCommand command = command(bank.depositAccountIds().get(0), 100, UUID.randomUUID().toString());

		assertThat(withdrawals.withdraw(command).replayed()).isFalse();
		WithdrawalResult again = withdrawals.withdraw(command);

		assertThat(again.replayed()).isTrue();
		assertThat(cash(bank)).isEqualTo(9_900);
	}

	/** One customer, many requests, a nearly empty reserve: fast and slow paths meet on the same two rows. */
	@Test
	@Timeout(180)
	void sameCustomerOnFastAndSlowPathNeverDeadlocks() throws Exception {
		CreatedBank bank = bank(1_000, 20_000, 20_000, List.of(100_000L));

		assertThat(fire(bank, 1, 100)).allMatch(r -> r.status() == WithdrawalStatus.SETTLED);
		assertClean(bank);
	}

	/** Without this, every other test would still pass if the fast path never ran. */
	@Test
	void plainWithdrawalsTakeTheFastPathOnceWarm() {
		CreatedBank bank = bank(1_000_000, 0, 0, Collections.nCopies(8, 1_000L));
		for (long account : bank.depositAccountIds()) {
			withdrawals.withdraw(command(account, 100, UUID.randomUUID().toString()));
		}
		double before = fallbacks();
		for (long account : bank.depositAccountIds()) {
			withdrawals.withdraw(command(account, 100, UUID.randomUUID().toString()));
		}

		assertThat(fallbacks() - before).isZero();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account WHERE bank_id = ? AND shard_no > 0", Integer.class,
				bank.bankId())).isEqualTo(expectedShards());
		assertThat(jdbc.queryForObject(
				"SELECT COUNT(*) FROM journal_entry WHERE bank_id = ? AND kind = 'RESERVE_TRANSFER'", Integer.class,
				bank.bankId()) > 0).isEqualTo(expectedShards() > 0);
		assertClean(bank);
	}

	/** Shard accounts a bank has once warm, primary excluded. */
	int expectedShards() {
		return 0;
	}

	private double fallbacks() {
		return meters.counter("bankrun.ledger.fastpath.fallbacks").count();
	}

	/** A failure committing while a withdrawal waits for its reserve row must be seen by that withdrawal. */
	@Test
	@Timeout(60)
	void failureCommittedWhileWaitingForTheReserveRejects() throws Exception {
		CreatedBank bank = bank(10_000, 0, 0, List.of(1_000L));
		long customer = bank.depositAccountIds().get(0);
		// a first request, so that under SHARDED the customer's reserve row exists before the lock below
		withdrawals.withdraw(command(customer, 100, UUID.randomUUID().toString()));

		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			Future<WithdrawalResult> waiting = new TransactionTemplate(transactions).execute(status -> {
				jdbc.queryForList("""
						SELECT ab.account_id FROM account_balance ab JOIN account a ON a.id = ab.account_id
						WHERE a.bank_id = ? AND a.type = 'CASH_RESERVE' ORDER BY ab.account_id FOR UPDATE OF ab""",
						bank.bankId());
				jdbc.update("""
						UPDATE bank_treasury SET status = 'FAILED', failure_reason = 'ILLIQUID', failed_at = now(),
						failed_by_key = 'test' WHERE bank_id = ?""", bank.bankId());
				Future<WithdrawalResult> f = executor
						.submit(() -> withdrawals.withdraw(command(customer, 100, UUID.randomUUID().toString())));
				pause();
				assertThat(f.isDone()).as("blocked behind the failing transaction").isFalse();
				return f;
			});

			WithdrawalResult result = waiting.get(30, TimeUnit.SECONDS);
			assertThat(result.rejectReason()).isEqualTo(RejectReason.BANK_FAILED);
			assertThat(cash(bank)).isEqualTo(9_900);
		}
		finally {
			executor.shutdownNow();
		}
	}

	private static void pause() {
		try {
			Thread.sleep(500);
		}
		catch (InterruptedException e) {
			throw new IllegalStateException(e);
		}
	}

	private CreatedBank bank(long cash, long l1, long l2a, List<Long> deposits) {
		long equity = 1_000;
		long totalDeposits = deposits.stream().mapToLong(Long::longValue).sum();
		long loans = Math.max(0, totalDeposits + equity - cash - l1 - l2a);
		return treasury.createBank(TreasuryFixtures.command("reserve-" + UUID.randomUUID(), cash, l1, l2a, loans,
				deposits, 1_000, true));
	}

	private static WithdrawalCommand command(long account, long amount, String key) {
		return new WithdrawalCommand(account, Money.of(amount, "EGP"), key, "reserve-test");
	}

	private List<WithdrawalResult> fire(CreatedBank bank, int customers, long amount) throws Exception {
		List<Future<WithdrawalResult>> futures = new ArrayList<>();
		List<WithdrawalResult> results = new ArrayList<>();
		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			for (int i = 0; i < TASKS; i++) {
				long account = bank.depositAccountIds().get(i % customers);
				String key = UUID.randomUUID().toString();
				futures.add(executor.submit(() -> withdrawals.withdraw(command(account, amount, key))));
			}
			for (Future<WithdrawalResult> f : futures) {
				results.add(f.get(120, TimeUnit.SECONDS));
			}
		}
		return results;
	}

	private long cash(CreatedBank bank) {
		return ledger.balanceSheet(bank.bankId()).total(AccountType.CASH_RESERVE).amountMinor();
	}

	private void assertClean(CreatedBank bank) {
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
		assertThat(ledger.balanceSheet(bank.bankId()).balanced()).isTrue();
		assertThat(treasury.liquidity(bank.bankId()).balanceSheetBalanced()).isTrue();
	}
}
