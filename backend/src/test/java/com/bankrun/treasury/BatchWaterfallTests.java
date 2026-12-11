package com.bankrun.treasury;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import com.bankrun.ledger.BatchLedgerService;
import com.bankrun.ledger.BatchOutcome;
import com.bankrun.ledger.BatchWithdrawalResult;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.LiquidityPort;
import com.bankrun.ledger.WithdrawalBatch;
import com.bankrun.ledger.WithdrawalCommand;
import com.bankrun.ledger.WithdrawalService;
import com.bankrun.ledger.WithdrawalStatus;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** Batch settlement over the real treasury port (M3 plan D3/D4) against PostgreSQL. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class BatchWaterfallTests {

	@Autowired
	private TreasuryService treasury;
	@Autowired
	private BatchLedgerService batches;
	@Autowired
	private WithdrawalService withdrawals;
	@Autowired
	private LedgerService ledger;
	@Autowired
	private LiquidityPort port;
	@Autowired
	private TransactionTemplate tx;
	@Autowired
	private JdbcTemplate jdbc;

	private BatchWithdrawalResult settle(CreatedBank bank, String prefix, long[] accounts, long... amounts) {
		return tx.execute(s -> batches.settleWithdrawals(new WithdrawalBatch(bank.bankId(), Currency.getInstance("EGP"),
				accounts, amounts, prefix, "sim", 77L, 600L)));
	}

	private static long[] depositIds(CreatedBank bank) {
		return bank.depositAccountIds().stream().mapToLong(Long::longValue).toArray();
	}

	private static String prefix() {
		return "sim:" + UUID.randomUUID() + ":t1:";
	}

	private long balance(long accountId) {
		return ledger.balanceOf(accountId).balance().amountMinor();
	}

	private long raisable(long bankId) {
		return tx.execute(s -> port.raisableCash(bankId));
	}

	/** Keys (without the batch prefix) of the waterfall entries, in posting order; all must carry the sim stamp. */
	private List<String> waterfallKeys(CreatedBank bank, String prefix) {
		List<Map<String, Object>> rows = jdbc.queryForList("SELECT idempotency_key, sim_run_id, sim_time "
				+ "FROM journal_entry WHERE bank_id = ? AND idempotency_key LIKE ? ORDER BY id", bank.bankId(),
				prefix + "wf%");
		assertThat(rows).allSatisfy(r -> {
			assertThat(r.get("sim_run_id")).isEqualTo(77L);
			assertThat(r.get("sim_time")).isEqualTo(600L);
		});
		return rows.stream().map(r -> ((String) r.get("idempotency_key")).substring(prefix.length())).toList();
	}

	private void assertConsistent(CreatedBank bank) {
		assertThat(ledger.balanceSheet(bank.bankId()).balanced()).isTrue();
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void raisableCashIsTheWholeWaterfallAndZeroForUnmanagedBanks() {
		CreatedBank bank = treasury.createBank(TreasuryFixtures.scenarioA());

		// L1 2000 + L2A floor(4000 x 0.95) 3800 + CB floor(7500 / 1.01) 7425; nothing left to fire-sell
		assertThat(raisable(bank.bankId())).isEqualTo(13_225);
		treasury.setCentralBankFacility(bank.bankId(), false);
		assertThat(raisable(bank.bankId())).isEqualTo(12_800);
		assertThat(raisable(Long.MAX_VALUE)).isZero();
	}

	@Test
	void aDrainingBatchRunsOneStampedWaterfall() {
		CreatedBank bank = treasury.createBank(TreasuryFixtures.scenarioA());
		String prefix = prefix();

		BatchWithdrawalResult result = settle(bank, prefix, depositIds(bank), 500, 4500, 4000);

		assertThat(result.outcomes()).containsOnly(BatchOutcome.SETTLED);
		assertThat(result.waterfallCalls()).isEqualTo(1);
		assertThat(result.bankFailed()).isFalse();
		assertThat(waterfallKeys(bank, prefix)).containsExactly("wf0:l1", "wf0:l2a", "wf0:cb");
		assertThat(balance(bank.accounts().cashReserve())).isZero();
		assertThat(balance(depositIds(bank)[2])).isEqualTo(6_000);
		assertConsistent(bank);
	}

	@Test
	void illiquidMidBatchPaysThePrefixAndFailsTheRest() {
		CreatedBank bank = treasury.createBank(TreasuryFixtures.scenarioA());
		String prefix = prefix();

		BatchWithdrawalResult result = settle(bank, prefix, depositIds(bank), 500, 4500, 10_000);

		assertThat(result.outcomes()).containsExactly(BatchOutcome.SETTLED, BatchOutcome.SETTLED,
				BatchOutcome.REJECTED_BANK_FAILED);
		assertThat(result.bankFailed()).isTrue();
		assertThat(result.settledMinor()).isEqualTo(5_000);
		assertThat(result.balancesAfter()).containsExactly(0L, 0L, 10_000L);
		assertThat(waterfallKeys(bank, prefix)).containsExactly("wf0:l1", "wf0:l2a");
		assertThat(treasury.status(bank.bankId())).isEqualTo(BankStatus.FAILED);
		assertThat(treasury.liquidity(bank.bankId()).failureReason()).isEqualTo(FailureReason.ILLIQUID);
		assertThat(raisable(bank.bankId())).isZero();
		assertConsistent(bank);
	}

	@Test
	void insolventMidBatchPaysTheFundedPrefixAndFailsTheRest() {
		// Scenario B (CB off, equity 500) with the second depositor split, so that the funded prefix holds two
		CreatedBank bank = treasury.createBank(TreasuryFixtures.command("B " + UUID.randomUUID(), 1000, 2000, 4000,
				10_000, List.of(9000L, 100L, 7400L), 1000, false));
		String prefix = prefix();

		BatchWithdrawalResult result = settle(bank, prefix, depositIds(bank), 9000, 100, 7400);

		assertThat(result.outcomes()).containsExactly(BatchOutcome.SETTLED, BatchOutcome.SETTLED,
				BatchOutcome.REJECTED_BANK_FAILED);
		assertThat(result.bankFailed()).isTrue();
		assertThat(result.waterfallCalls()).isEqualTo(1);
		assertThat(waterfallKeys(bank, prefix)).containsExactly("wf0:l1", "wf0:l2a", "wf0:fire");
		LiquidityReport report = treasury.liquidity(bank.bankId());
		assertThat(report.failureReason()).isEqualTo(FailureReason.INSOLVENT);
		assertThat(report.loansMinor()).isEqualTo(6_714);
		assertThat(report.equityMinor()).isEqualTo(-686);
		assertThat(report.customerDepositsMinor()).isEqualTo(7_400);
		assertConsistent(bank);
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void oneBatchEqualsFiftySingleWithdrawalsUpToRounding(boolean cbEnabled) {
		SplittableRandom random = new SplittableRandom(2024);
		long[] deposits = new long[50];
		long[] amounts = new long[50];
		long total = 0;
		for (int i = 0; i < deposits.length; i++) {
			deposits[i] = 1_000 + random.nextLong(100_000);
			amounts[i] = 1 + random.nextLong(deposits[i]);
			total += deposits[i];
		}
		List<Long> openings = java.util.Arrays.stream(deposits).boxed().toList();
		CreatedBank batched = treasury.createBank(TreasuryFixtures.command("batched " + UUID.randomUUID(), total / 50,
				total / 10, total / 5, total, openings, 20_000, cbEnabled));
		CreatedBank single = treasury.createBank(TreasuryFixtures.command("single " + UUID.randomUUID(), total / 50,
				total / 10, total / 5, total, openings, 20_000, cbEnabled));
		long[] singleIds = depositIds(single);

		BatchWithdrawalResult result = settle(batched, prefix(), depositIds(batched), amounts);

		String run = UUID.randomUUID().toString();
		for (int i = 0; i < amounts.length; i++) {
			WithdrawalStatus status = withdrawals.withdraw(new WithdrawalCommand(singleIds[i],
					Money.of(amounts[i], "EGP"), run + "-" + i, "tester")).status();
			assertThat(status).isEqualTo(WithdrawalStatus.SETTLED);
			assertThat(result.outcomes()[i]).isEqualTo(BatchOutcome.SETTLED);
			assertThat(result.balancesAfter()[i]).isEqualTo(balance(singleIds[i]));
		}
		assertThat(batches.balancesOf(depositIds(batched))).containsExactly(batches.balancesOf(singleIds));
		assertThat(result.bankFailed()).isFalse();
		assertThat(treasury.status(single.bankId())).isEqualTo(BankStatus.OPERATING);

		long singleCalls = jdbc.queryForObject("SELECT count(DISTINCT regexp_replace(idempotency_key, ':[a-z0-9]+$', '')) "
				+ "FROM journal_entry WHERE bank_id = ? AND idempotency_key LIKE 'waterfall:%'", Long.class,
				single.bankId());
		long difference = Math.abs(assets(batched) - assets(single));
		System.out.println("M3_METRIC twin_bank_cb_" + cbEnabled + " difference=" + difference + " batch_calls="
				+ result.waterfallCalls() + " single_calls=" + singleCalls);
		assertThat(result.waterfallCalls()).isPositive();
		// at most 1 minor unit per sale step per raise call; the one-by-one bank makes far more calls than the batch
		assertThat(difference).isLessThanOrEqualTo(3L * Math.max(result.waterfallCalls(), singleCalls));
		assertConsistent(batched);
		assertConsistent(single);
	}

	private long assets(CreatedBank bank) {
		BankAccountIds a = bank.accounts();
		return balance(a.cashReserve()) + balance(a.hqlaL1()) + balance(a.hqlaL2a()) + balance(a.loans());
	}
}
