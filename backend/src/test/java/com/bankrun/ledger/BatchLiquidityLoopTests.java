package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The batch settlement loop (M3 plan D3) against a scripted fake {@link LiquidityPort}. The fake is {@code @Primary}
 * and imported only by this class, so its Spring context is never shared with other tests.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, BatchLiquidityLoopTests.FakePortConfig.class})
class BatchLiquidityLoopTests {

	private static final Currency EGP = Currency.getInstance("EGP");

	enum Mode { REFILL, BANK_FAILED, INSOLVENT }

	record RaiseCall(long shortfall, String prefix, String createdBy, Long simRunId, Long simTime) {}

	static class Script {
		BankAccounts bank;
		Mode mode = Mode.REFILL;
		long raisableCash;
		boolean failed;
		boolean gateClosed;
		final List<RaiseCall> calls = new ArrayList<>();
	}

	static class ScriptedPort implements LiquidityPort {

		final Map<Long, Script> scripts = new ConcurrentHashMap<>();
		private final LedgerService ledger;

		ScriptedPort(LedgerService ledger) {
			this.ledger = ledger;
		}

		@Override
		public Set<Long> withdrawalLockSet(long bankId) {
			return Set.of(scripts.get(bankId).bank.equityAccountId());
		}

		@Override
		public boolean isFailed(long bankId) {
			return scripts.get(bankId).failed;
		}

		@Override
		public boolean isWithdrawalGateClosed(long bankId) {
			return scripts.get(bankId).gateClosed;
		}

		@Override
		public long raisableCash(long bankId) {
			return scripts.get(bankId).raisableCash;
		}

		@Override
		public LiquidityResult raiseCash(long bankId, Money shortfall, String prefix, String createdBy) {
			throw new AssertionError("the batch path must use the sim-stamped overload");
		}

		@Override
		public LiquidityResult raiseCash(long bankId, Money shortfall, String prefix, String createdBy, Long simRunId,
				Long simTime) {
			Script script = scripts.get(bankId);
			script.calls.add(new RaiseCall(shortfall.amountMinor(), prefix, createdBy, simRunId, simTime));
			if (script.mode == Mode.BANK_FAILED) {
				script.failed = true;
				return LiquidityResult.BANK_FAILED;
			}
			ledger.post(NewEntry.of(bankId, EntryKind.CAPITAL, prefix + ":refill", createdBy,
					new NewPosting(script.bank.cashReserveAccountId(), shortfall),
					new NewPosting(script.bank.equityAccountId(), shortfall.negate())));
			script.failed = script.mode == Mode.INSOLVENT;
			return LiquidityResult.RAISED;
		}
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class FakePortConfig {
		@Bean
		@Primary
		ScriptedPort scriptedPort(LedgerService ledger) {
			return new ScriptedPort(ledger);
		}
	}

	@Autowired
	private BatchLedgerService batches;
	@Autowired
	private LedgerService ledger;
	@Autowired
	private AccountService accounts;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private TransactionTemplate tx;
	@Autowired
	private ScriptedPort port;

	private Script script;
	private long[] customers;

	/** A bank with {@code n} customers of 100 each whose reserve is then drained to {@code reserve}. */
	private void setUpBank(int n, long reserve) {
		script = new Script();
		script.bank = new LedgerFixtures(accounts).newBank(1_000, "EGP");
		port.scripts.put(script.bank.bankId(), script);
		long[] opening = new long[n];
		Arrays.fill(opening, 100);
		customers = tx.execute(s -> batches.openFundedDepositAccounts(new OpenDepositAccountsCommand(
				script.bank.bankId(), opening, "sim:" + LedgerFixtures.uniqueKey() + ":", "sim", null, null)))
				.accountIds();
		long drain = 1_000 + 100L * n - reserve;
		ledger.post(NewEntry.of(script.bank.bankId(), EntryKind.CAPITAL, "drain-" + LedgerFixtures.uniqueKey(),
				"test", new NewPosting(script.bank.equityAccountId(), Money.of(drain, "EGP")),
				new NewPosting(script.bank.cashReserveAccountId(), Money.of(-drain, "EGP"))));
	}

	private BatchWithdrawalResult settleAll(String prefix, long... amounts) {
		return tx.execute(s -> batches.settleWithdrawals(new WithdrawalBatch(script.bank.bankId(), EGP, customers,
				amounts, prefix, "sim", 11L, 900L)));
	}

	private long[] hundreds() {
		long[] amounts = new long[customers.length];
		Arrays.fill(amounts, 100);
		return amounts;
	}

	private long withdrawalEntries() {
		return jdbc.queryForObject("SELECT COUNT(*) FROM journal_entry WHERE bank_id = ? AND kind = 'WITHDRAWAL'",
				Long.class, script.bank.bankId());
	}

	private static String prefix() {
		return "sim:" + LedgerFixtures.uniqueKey() + ":";
	}

	@Test
	void raisesAreSizedToTheLargestPrefixTheCapacityCovers() {
		setUpBank(10, 250);
		script.raisableCash = 300;
		String prefix = prefix();

		BatchWithdrawalResult r = settleAll(prefix, hundreds());

		assertThat(r.outcomes()).containsOnly(BatchOutcome.SETTLED);
		assertThat(r.balancesAfter()).containsOnly(0L);
		assertThat(r.settledCount()).isEqualTo(10);
		assertThat(r.settledMinor()).isEqualTo(1_000);
		assertThat(r.waterfallCalls()).isEqualTo(3);
		assertThat(r.bankFailed()).isFalse();
		assertThat(r.reserveAfterMinor()).isZero();
		// pay 2 (reserve 50); raise for 3 more, then 3, then the last 2
		assertThat(script.calls).containsExactly(
				new RaiseCall(250, prefix + "wf0", "sim", 11L, 900L),
				new RaiseCall(300, prefix + "wf1", "sim", 11L, 900L),
				new RaiseCall(200, prefix + "wf2", "sim", 11L, 900L));
		assertThat(withdrawalEntries()).isEqualTo(10);
		assertThat(ledger.reconcile(script.bank.bankId()).clean()).isTrue();
	}

	@Test
	void zeroCapacityStillTerminatesOneRequestAtATime() {
		setUpBank(5, 0);

		BatchWithdrawalResult r = settleAll(prefix(), hundreds());

		assertThat(r.outcomes()).containsOnly(BatchOutcome.SETTLED);
		assertThat(r.waterfallCalls()).isEqualTo(5);
		assertThat(script.calls).extracting(RaiseCall::shortfall).containsOnly(100L);
		assertThat(ledger.reconcile(script.bank.bankId()).clean()).isTrue();
	}

	@Test
	void illiquidMidBatchKeepsThePaidPrefixAndFailsTheRest() {
		setUpBank(5, 250);
		script.mode = Mode.BANK_FAILED;

		BatchWithdrawalResult r = settleAll(prefix(), 100, 100, 100, 101, 100);

		assertThat(r.outcomes()).containsExactly(BatchOutcome.SETTLED, BatchOutcome.SETTLED,
				BatchOutcome.REJECTED_BANK_FAILED, BatchOutcome.REJECTED_INSUFFICIENT_FUNDS,
				BatchOutcome.REJECTED_BANK_FAILED);
		assertThat(r.balancesAfter()).containsExactly(0, 0, 100, 100, 100);
		assertThat(r.bankFailed()).isTrue();
		assertThat(r.settledCount()).isEqualTo(2);
		assertThat(r.waterfallCalls()).isEqualTo(1);
		assertThat(r.reserveAfterMinor()).isEqualTo(50);
		assertThat(withdrawalEntries()).isEqualTo(2);
		assertThat(ledger.reconcile(script.bank.bankId()).clean()).isTrue();
	}

	@Test
	void insolventAfterRaisePaysTheFundedPrefixAndRejectsTheRest() {
		setUpBank(6, 250);
		script.mode = Mode.INSOLVENT;
		script.raisableCash = 150;

		BatchWithdrawalResult r = settleAll(prefix(), hundreds());

		assertThat(r.outcomes()).containsExactly(BatchOutcome.SETTLED, BatchOutcome.SETTLED, BatchOutcome.SETTLED,
				BatchOutcome.SETTLED, BatchOutcome.REJECTED_BANK_FAILED, BatchOutcome.REJECTED_BANK_FAILED);
		assertThat(r.bankFailed()).isTrue();
		assertThat(r.settledMinor()).isEqualTo(400);
		assertThat(r.waterfallCalls()).isEqualTo(1);
		assertThat(r.reserveAfterMinor()).isZero();
		assertThat(withdrawalEntries()).isEqualTo(4);
		assertThat(ledger.reconcile(script.bank.bankId()).clean()).isTrue();
	}

	@Test
	void closedGateAndFailedBankPostNothing() {
		setUpBank(3, 300);
		script.gateClosed = true;

		BatchWithdrawalResult gated = settleAll(prefix(), hundreds());

		assertThat(gated.outcomes()).containsOnly(BatchOutcome.REJECTED_GATE_CLOSED);
		assertThat(gated.bankFailed()).isFalse();
		assertThat(gated.balancesAfter()).containsExactly(100, 100, 100);
		assertThat(gated.reserveAfterMinor()).isEqualTo(300);

		script.failed = true;
		BatchWithdrawalResult failed = settleAll(prefix(), hundreds());

		assertThat(failed.outcomes()).containsOnly(BatchOutcome.REJECTED_BANK_FAILED);
		assertThat(failed.bankFailed()).isTrue();
		assertThat(script.calls).isEmpty();
		assertThat(withdrawalEntries()).isZero();
	}
}
