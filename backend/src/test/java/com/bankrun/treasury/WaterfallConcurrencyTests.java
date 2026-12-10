package com.bankrun.treasury;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.RejectReason;
import com.bankrun.ledger.WithdrawalCommand;
import com.bankrun.ledger.WithdrawalResult;
import com.bankrun.ledger.WithdrawalService;
import com.bankrun.ledger.WithdrawalStatus;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 300 truly concurrent withdrawals on ONE treasury-managed bank while the waterfall sells assets, borrows from the
 * central bank and fire-sells loans, against a real PostgreSQL. Every withdrawal locks 9 balance rows (customer,
 * reserve and the 7 bank-level accounts) in one ascending-id statement (M2 plan D2); this test is the measurement
 * and the proof that this widened lock set neither deadlocks nor double-spends.
 */
@SpringBootTest
@Import({ TestcontainersConfiguration.class, WaterfallConcurrencyTests.FailureRecorder.class })
class WaterfallConcurrencyTests {

	private static final int TASKS = 300;
	private static final long SEED = 2026;

	/** Collects every BankFailed event published by any thread. */
	@TestConfiguration
	static class FailureRecorder {

		static final List<BankFailed> EVENTS = Collections.synchronizedList(new ArrayList<>());

		@EventListener
		void on(BankFailed event) {
			EVENTS.add(event);
		}
	}

	@Autowired
	private TreasuryService treasury;

	@Autowired
	private WithdrawalService withdrawals;

	@Autowired
	private LedgerService ledger;

	@Autowired
	private JdbcTemplate jdbc;

	/** Waterfall runs mid-run (cash, L1, L2A sold, then CB drawn) and the bank survives. Customers collide. */
	@Test
	@Timeout(180)
	void waterfallUnderLoadKeepsLedgerExactAndBankOperating() throws Exception {
		Outcome o = run("waterfall-survives", 50_000, 200_000, 300_000, 2_000_000, 8_000, true, 1_000, 8_000, false,
				null);
		System.out.println("M2_METRIC waterfall_withdrawals_300_ms=" + o.elapsedMs + " settled=" + o.settled
				+ " rejected=" + o.rejected + " lock_rows_per_withdrawal=9");
		assertThat(o.status).isEqualTo(BankStatus.OPERATING);
		assertThat(o.waterfallEntries).as("waterfall must have triggered").isPositive();
		assertThat(o.cbLoans).as("CB step must have triggered").isPositive();
	}

	/** CB off: loans are fire-sold until net equity is gone. The bank fails INSOLVENT exactly once, mid-run. */
	@Test
	@Timeout(180)
	void insolventFailureMidRunHappensExactlyOnce() throws Exception {
		Outcome o = run("insolvent-midrun", 20_000, 50_000, 100_000, 2_000_000, 6_000, false, 1_000, 6_000, true,
				FailureReason.INSOLVENT);
		System.out.println("M2_METRIC waterfall_insolvent_300_ms=" + o.elapsedMs + " settled=" + o.settled
				+ " rejected=" + o.rejected + " rejected_bank_failed=" + o.rejectedBankFailed);
		assertThat(o.status).isEqualTo(BankStatus.FAILED);
		assertThat(o.rejectedBankFailed).as("withdrawals after failure are rejected").isPositive();
		assertThat(o.settled).isPositive();
	}

	/** CB on but collateral too small: the plan cannot cover, the bank fails ILLIQUID exactly once, mid-run. */
	@Test
	@Timeout(180)
	void illiquidFailureMidRunHappensExactlyOnce() throws Exception {
		Outcome o = run("illiquid-midrun", 10_000, 30_000, 100_000, 500_000, 2_000, true, 1_500, 2_000, true,
				FailureReason.ILLIQUID);
		System.out.println("M2_METRIC waterfall_illiquid_300_ms=" + o.elapsedMs + " settled=" + o.settled
				+ " rejected=" + o.rejected + " rejected_bank_failed=" + o.rejectedBankFailed);
		assertThat(o.status).isEqualTo(BankStatus.FAILED);
		assertThat(o.rejectedBankFailed).as("withdrawals after failure are rejected").isPositive();
		assertThat(o.settled).isPositive();
	}

	private record Outcome(long elapsedMs, long settled, long rejected, long rejectedBankFailed, long waterfallEntries,
			long cbLoans, BankStatus status) {}

	private Outcome run(String label, long cash, long l1, long l2a, long loans, long depositEach, boolean cbOn,
			long minAmount, long maxAmount, boolean distinctCustomers, FailureReason expectedFailure)
			throws Exception {
		int before = FailureRecorder.EVENTS.size();
		List<Long> deposits = new ArrayList<>();
		for (int i = 0; i < TASKS; i++) {
			deposits.add(depositEach);
		}
		CreatedBank bank = treasury.createBank(TreasuryFixtures.command(label + "-" + UUID.randomUUID(), cash, l1,
				l2a, loans, deposits, 1_000, cbOn));
		long bankId = bank.bankId();
		BankAccountIds a = bank.accounts();
		String ctx = label + " seed=" + SEED + " bank=" + bankId;

		// all randomness before the start gate
		SplittableRandom random = new SplittableRandom(SEED);
		int[] customer = new int[TASKS];
		long[] amount = new long[TASKS];
		String[] keys = new String[TASKS];
		for (int i = 0; i < TASKS; i++) {
			customer[i] = distinctCustomers ? i : random.nextInt(TASKS);
			amount[i] = minAmount + random.nextLong(maxAmount - minAmount + 1);
			keys[i] = label + "-" + i + "-" + UUID.randomUUID();
		}

		long depositsBefore = sumDeposits(bank);
		long cashBefore = balance(a.cashReserve());
		long equityBefore = netEquity(a);

		CountDownLatch ready = new CountDownLatch(TASKS);
		CountDownLatch start = new CountDownLatch(1);
		List<Future<WithdrawalResult>> futures = new ArrayList<>();
		List<WithdrawalResult> results = new ArrayList<>();
		List<Throwable> errors = new ArrayList<>();
		long elapsedMs;
		ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
		try {
			for (int i = 0; i < TASKS; i++) {
				final int n = i;
				futures.add(executor.submit(() -> {
					ready.countDown();
					start.await();
					return withdrawals.withdraw(new WithdrawalCommand(bank.depositAccountIds().get(customer[n]),
							Money.of(amount[n], "EGP"), keys[n], "waterfall-concurrency"));
				}));
			}
			assertThat(ready.await(30, TimeUnit.SECONDS)).as(ctx + " all tasks started").isTrue();
			long t0 = System.nanoTime();
			start.countDown();
			for (Future<WithdrawalResult> f : futures) {
				try {
					results.add(f.get(120, TimeUnit.SECONDS)); // a deadlock fails here instead of hanging
				}
				catch (Exception e) {
					errors.add(e);
				}
			}
			elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
		}
		finally {
			executor.shutdownNow();
		}

		// no deadlock, no lock timeout (ledger-busy), no other exception
		assertThat(errors).as(ctx + " unexpected exceptions (deadlock / lock timeout / bug)").isEmpty();
		// no lost request
		assertThat(results).as(ctx).hasSize(TASKS);

		long settled = 0;
		long settledSum = 0;
		long rejected = 0;
		long rejectedBankFailed = 0;
		long[] settledPerCustomer = new long[TASKS];
		for (int i = 0; i < TASKS; i++) {
			WithdrawalResult r = results.get(i);
			assertThat(r.replayed()).as(ctx).isFalse();
			assertThat(r.amount().amountMinor()).as(ctx + " task " + i).isEqualTo(amount[i]);
		}
		// results were collected in submission order
		for (int i = 0; i < TASKS; i++) {
			WithdrawalResult r = results.get(i);
			if (r.status() == WithdrawalStatus.SETTLED) {
				settled++;
				settledSum += amount[i];
				settledPerCustomer[customer[i]] += amount[i];
			}
			else {
				assertThat(r.status()).as(ctx).isEqualTo(WithdrawalStatus.REJECTED);
				assertThat(r.rejectReason()).as(ctx).isIn(RejectReason.INSUFFICIENT_FUNDS, RejectReason.BANK_FAILED);
				rejected++;
				if (r.rejectReason() == RejectReason.BANK_FAILED) {
					rejectedBankFailed++;
				}
			}
		}
		assertThat(settled + rejected).as(ctx + " settled + rejected").isEqualTo(TASKS);

		// every request persisted exactly once, with distinct keys
		List<String> storedKeys = jdbc.queryForList(
				"SELECT idempotency_key FROM withdrawal_request WHERE idempotency_key LIKE ?", String.class,
				label + "-%-%");
		Set<String> mine = new HashSet<>(List.of(keys));
		long persisted = storedKeys.stream().filter(mine::contains).count();
		assertThat(persisted).as(ctx + " persisted requests").isEqualTo(TASKS);

		// no double-spend: deposits fell by exactly the settled sum, per customer too, and never below 0
		assertThat(sumDeposits(bank)).as(ctx + " deposits").isEqualTo(depositsBefore - settledSum);
		for (int i = 0; i < TASKS; i++) {
			long b = balance(bank.depositAccountIds().get(i));
			assertThat(b).as(ctx + " customer " + i).isEqualTo(depositEach - settledPerCustomer[i])
					.isGreaterThanOrEqualTo(0);
		}
		assertThat(jdbc.queryForObject("""
				SELECT COUNT(*) FROM account_balance ab JOIN account x ON x.id = ab.account_id
				WHERE x.bank_id = ? AND x.type <> 'EQUITY' AND ab.balance_minor < 0""", Long.class, bankId))
				.as(ctx + " negative balances").isZero();

		// cash paid out == sum of settled amounts == decrease in deposits
		Long paidOut = jdbc.queryForObject("""
				SELECT COALESCE(-SUM(p.amount_minor), 0) FROM posting p JOIN journal_entry e ON e.id = p.entry_id
				WHERE e.bank_id = ? AND e.kind = 'WITHDRAWAL' AND p.account_id = ?""", Long.class, bankId,
				a.cashReserve());
		assertThat(paidOut).as(ctx + " cash paid out").isEqualTo(settledSum);
		Long withdrawalEntries = jdbc.queryForObject(
				"SELECT COUNT(*) FROM journal_entry WHERE bank_id = ? AND kind = 'WITHDRAWAL'", Long.class, bankId);
		assertThat(withdrawalEntries).as(ctx + " one WITHDRAWAL entry per settled request").isEqualTo(settled);

		// cash conservation: cash = before + raised by the waterfall - paid out (nothing else touches it)
		Long raised = jdbc.queryForObject("""
				SELECT COALESCE(SUM(p.amount_minor), 0) FROM posting p JOIN journal_entry e ON e.id = p.entry_id
				WHERE e.bank_id = ? AND e.kind IN ('ASSET_SALE','CB_LOAN','FIRE_SALE') AND p.account_id = ?""",
				Long.class, bankId, a.cashReserve());
		assertThat(balance(a.cashReserve())).as(ctx + " cash conservation")
				.isEqualTo(cashBefore + raised - settledSum).isGreaterThanOrEqualTo(0);

		// waterfall journal keys are unique per withdrawal (no double sale of the same request)
		Long dupes = jdbc.queryForObject("""
				SELECT COUNT(*) FROM (SELECT idempotency_key FROM journal_entry WHERE bank_id = ?
				GROUP BY idempotency_key HAVING COUNT(*) > 1) d""", Long.class, bankId);
		assertThat(dupes).as(ctx + " duplicate journal keys").isZero();

		// invariant 2 and reconciliation
		assertThat(ledger.balanceSheet(bankId).balanced()).as(ctx + " invariant 2").isTrue();
		assertThat(ledger.reconcile(bankId).clean()).as(ctx + " reconcile").isTrue();
		LiquidityReport report = treasury.liquidity(bankId);
		assertThat(report.balanceSheetBalanced()).as(ctx).isTrue();
		assertThat(netEquity(a)).as(ctx + " net equity only ever falls (losses and fees)")
				.isLessThanOrEqualTo(equityBefore);

		// the bank fails at most once, and the DB agrees with the events
		BankStatus status = treasury.status(bankId);
		List<BankFailed> failedEvents;
		synchronized (FailureRecorder.EVENTS) {
			failedEvents = new ArrayList<>(FailureRecorder.EVENTS.subList(before, FailureRecorder.EVENTS.size()));
		}
		long failedForBank = failedEvents.stream().filter(e -> e.bankId() == bankId).count();
		if (status == BankStatus.FAILED) {
			assertThat(failedForBank).as(ctx + " BankFailed events").isEqualTo(1);
			assertThat(report.failureReason()).as(ctx).isEqualTo(expectedFailure != null ? expectedFailure
					: report.failureReason());
			assertThat(rejectedBankFailed).as(ctx + " rejected after failure").isPositive();
		}
		else {
			assertThat(failedForBank).as(ctx + " BankFailed events").isZero();
			assertThat(rejectedBankFailed).as(ctx).isZero();
			assertThat(report.failureReason()).isNull();
		}
		if (expectedFailure != null) {
			assertThat(status).as(ctx + " expected failure").isEqualTo(BankStatus.FAILED);
			assertThat(report.failureReason()).as(ctx).isEqualTo(expectedFailure);
		}

		long waterfallEntries = countKinds(bankId, "ASSET_SALE", "FIRE_SALE", "CB_LOAN");
		long cbLoans = countKinds(bankId, "CB_LOAN");
		return new Outcome(elapsedMs, settled, rejected, rejectedBankFailed, waterfallEntries, cbLoans, status);
	}

	private long countKinds(long bankId, String... kinds) {
		String in = String.join(",", java.util.Collections.nCopies(kinds.length, "?"));
		Object[] args = new Object[kinds.length + 1];
		args[0] = bankId;
		System.arraycopy(kinds, 0, args, 1, kinds.length);
		return jdbc.queryForObject("SELECT COUNT(*) FROM journal_entry WHERE bank_id = ? AND kind IN (" + in + ")",
				Long.class, args);
	}

	private long balance(long accountId) {
		return ledger.balanceOf(accountId).balance().amountMinor();
	}

	private long sumDeposits(CreatedBank bank) {
		return bank.depositAccountIds().stream().mapToLong(this::balance).sum();
	}

	private long netEquity(BankAccountIds a) {
		return balance(a.equity()) - balance(a.fireSaleLoss()) - balance(a.cbPenaltyExpense());
	}
}
