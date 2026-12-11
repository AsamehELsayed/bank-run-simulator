package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import java.util.Arrays;
import java.util.Currency;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

/** Set-based batch API against a real PostgreSQL, on unmanaged banks (no liquidity management). */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class BatchLedgerServiceTests {

	private static final Currency EGP = Currency.getInstance("EGP");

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

	private LedgerFixtures fixtures;

	@BeforeEach
	void setUp() {
		fixtures = new LedgerFixtures(accounts);
	}

	private OpenedDepositAccounts open(BankAccounts bank, long[] opening, String prefix) {
		return tx.execute(s -> batches.openFundedDepositAccounts(
				new OpenDepositAccountsCommand(bank.bankId(), opening, prefix, "sim", 7L, 300L)));
	}

	private BatchWithdrawalResult settle(BankAccounts bank, long[] ids, long[] amounts, String prefix) {
		return tx.execute(s -> batches.settleWithdrawals(
				new WithdrawalBatch(bank.bankId(), EGP, ids, amounts, prefix, "sim", 7L, 600L)));
	}

	private static String prefix() {
		return "sim:" + LedgerFixtures.uniqueKey() + ":";
	}

	private long balance(long accountId) {
		return ledger.balanceOf(accountId).balance().amountMinor();
	}

	private long count(String sql, Object... args) {
		return jdbc.queryForObject(sql, Long.class, args);
	}

	private long entryCount(long bankId) {
		return count("SELECT COUNT(*) FROM journal_entry WHERE bank_id = ?", bankId);
	}

	private long accountCount(long bankId) {
		return count("SELECT COUNT(*) FROM account WHERE bank_id = ?", bankId);
	}

	@Test
	void opensFundedAccountsWithOneDepositEntryEach() {
		BankAccounts bank = fixtures.newBank(5_000, "EGP");
		long[] opening = LongStream.range(0, 1_000).map(i -> 100 + i).toArray();
		long total = LongStream.of(opening).sum();
		String prefix = prefix();

		OpenedDepositAccounts opened = open(bank, opening, prefix);

		assertThat(opened.totalMinor()).isEqualTo(total);
		assertThat(opened.currency()).isEqualTo(EGP);
		assertThat(opened.accountIds()).hasSize(1_000).isSorted().doesNotHaveDuplicates();
		assertThat(batches.balancesOf(opened.accountIds())).containsExactly(opening);
		assertThat(balance(bank.cashReserveAccountId())).isEqualTo(5_000 + total);
		assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE bank_id = ? AND kind = 'DEPOSIT' "
				+ "AND sim_run_id = 7 AND sim_time = 300", bank.bankId())).isEqualTo(1_000);
		assertThat(count("""
				SELECT COUNT(*) FROM journal_entry je JOIN posting p ON p.entry_id = je.id
				 WHERE je.idempotency_key = ? AND p.account_id = ? AND p.amount_minor = ?""",
				prefix + 999, opened.accountIds()[999], -opening[999])).isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM account WHERE bank_id = ? AND type = 'CUSTOMER_DEPOSIT' "
				+ "AND customer_id IS NULL", bank.bankId())).isEqualTo(1_000);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
		// the identity sequences stay usable for single inserts
		assertThat(fixtures.newFundedCustomer(bank, 10)).isGreaterThan(opened.accountIds()[999]);
	}

	@Test
	void settlesFundedRequestsAndRejectsOverBalanceOnes() {
		BankAccounts bank = fixtures.newBank(1_000, "EGP");
		long[] ids = open(bank, new long[] {500, 600, 700, 800}, prefix()).accountIds();
		long[] reversed = {ids[3], ids[2], ids[1], ids[0]};
		String prefix = prefix();

		BatchWithdrawalResult r = settle(bank, reversed, new long[] {800, 701, 100, 50}, prefix);

		assertThat(r.outcomes()).containsExactly(BatchOutcome.SETTLED, BatchOutcome.REJECTED_INSUFFICIENT_FUNDS,
				BatchOutcome.SETTLED, BatchOutcome.SETTLED);
		assertThat(r.balancesAfter()).containsExactly(0, 700, 500, 450);
		assertThat(r.settledCount()).isEqualTo(3);
		assertThat(r.settledMinor()).isEqualTo(950);
		assertThat(r.waterfallCalls()).isZero();
		assertThat(r.bankFailed()).isFalse();
		assertThat(r.reserveAfterMinor()).isEqualTo(1_000 + 2_600 - 950);
		assertThat(balance(bank.cashReserveAccountId())).isEqualTo(r.reserveAfterMinor());
		assertThat(batches.balancesOf(reversed)).containsExactly(r.balancesAfter());
		assertThat(jdbc.queryForList("SELECT idempotency_key FROM journal_entry WHERE bank_id = ? "
				+ "AND kind = 'WITHDRAWAL' AND sim_run_id = 7 AND sim_time = 600", String.class, bank.bankId()))
				.containsExactlyInAnyOrder(prefix + "w" + ids[3], prefix + "w" + ids[1], prefix + "w" + ids[0]);
		assertThat(count("SELECT COUNT(*) FROM withdrawal_request w JOIN account a ON a.id = w.account_id "
				+ "WHERE a.bank_id = ?", bank.bankId())).isZero();
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void invalidAccountsRejectTheWholeBatch() {
		BankAccounts bank = fixtures.newBank(1_000, "EGP");
		long[] ids = open(bank, new long[] {500, 500}, prefix()).accountIds();
		BankAccounts other = fixtures.newBank(1_000, "EGP");
		long foreign = fixtures.newFundedCustomer(other, 500);
		long entries = entryCount(bank.bankId());

		assertThatThrownBy(() -> settle(bank, new long[] {ids[0], ids[0]}, new long[] {1, 1}, prefix()))
				.isInstanceOf(InvalidEntryException.class);
		for (long bad : new long[] {foreign, bank.equityAccountId(), bank.cashReserveAccountId()}) {
			assertThatThrownBy(() -> settle(bank, new long[] {ids[0], bad}, new long[] {1, 1}, prefix()))
					.isInstanceOf(InvalidEntryException.class);
		}
		assertThatThrownBy(() -> settle(bank, new long[] {ids[0], Long.MAX_VALUE - 3}, new long[] {1, 1}, prefix()))
				.isInstanceOf(AccountNotFoundException.class);
		assertThatThrownBy(() -> tx.execute(s -> batches.settleWithdrawals(new WithdrawalBatch(bank.bankId(),
				Currency.getInstance("USD"), ids, new long[] {1, 1}, prefix(), "sim", 7L, 600L))))
				.isInstanceOf(InvalidEntryException.class);

		assertThat(entryCount(bank.bankId())).isEqualTo(entries);
		assertThat(batches.balancesOf(ids)).containsExactly(500, 500);
		assertThat(balance(foreign)).isEqualTo(500);
	}

	@Test
	void commandsAreValidatedAndCopied() {
		long[] opening = {5};
		OpenDepositAccountsCommand cmd = new OpenDepositAccountsCommand(1, opening, "p:", "sim", null, null);
		opening[0] = 9;
		assertThat(cmd.openingMinor()).containsExactly(5);

		for (long[] bad : new long[][] {{}, {0}, {-1}, {Long.MAX_VALUE, 1}}) {
			assertThatThrownBy(() -> new OpenDepositAccountsCommand(1, bad, "p:", "sim", null, null))
					.isInstanceOf(InvalidEntryException.class);
		}
		for (String bad : new String[] {null, "", "a b", "x".repeat(281)}) {
			assertThatThrownBy(() -> new OpenDepositAccountsCommand(1, new long[] {1}, bad, "sim", null, null))
					.isInstanceOf(InvalidEntryException.class);
		}
		assertThatThrownBy(() -> new WithdrawalBatch(1, EGP, new long[] {1}, new long[] {1, 2}, "p:", "sim", 1, 1))
				.isInstanceOf(InvalidEntryException.class);
		assertThatThrownBy(() -> new WithdrawalBatch(1, EGP, new long[] {1}, new long[] {0}, "p:", "sim", 1, 1))
				.isInstanceOf(InvalidEntryException.class);
		assertThatThrownBy(() -> new WithdrawalBatch(1, EGP, new long[0], new long[0], "p:", "sim", 1, 1))
				.isInstanceOf(InvalidEntryException.class);
	}

	@Test
	void unknownBankOrAccountAndMissingTransactionAreRejected() {
		BankAccounts bank = fixtures.newBank(1_000, "EGP");

		assertThatThrownBy(() -> tx.execute(s -> batches.openFundedDepositAccounts(
				new OpenDepositAccountsCommand(Long.MAX_VALUE - 1, new long[] {1}, prefix(), "sim", null, null))))
				.isInstanceOf(InvalidEntryException.class);
		assertThatThrownBy(() -> batches.balancesOf(
				new long[] {bank.cashReserveAccountId(), Long.MAX_VALUE - 1}))
				.isInstanceOfSatisfying(AccountNotFoundException.class,
						e -> assertThat(e.accountId()).isEqualTo(Long.MAX_VALUE - 1));
		assertThatThrownBy(() -> batches.openFundedDepositAccounts(
				new OpenDepositAccountsCommand(bank.bankId(), new long[] {1}, prefix(), "sim", null, null)))
				.isInstanceOf(IllegalTransactionStateException.class);
	}

	@Test
	void reusedPrefixThrowsAndTheSecondTransactionLeavesNothing() {
		BankAccounts bank = fixtures.newBank(1_000, "EGP");
		String openPrefix = prefix();
		long[] ids = open(bank, new long[] {500, 500}, openPrefix).accountIds();
		String settlePrefix = prefix();
		settle(bank, ids, new long[] {10, 10}, settlePrefix);
		long entries = entryCount(bank.bankId());
		long accountRows = accountCount(bank.bankId());
		long reserve = balance(bank.cashReserveAccountId());

		assertThatThrownBy(() -> open(bank, new long[] {1, 2}, openPrefix))
				.isInstanceOf(DuplicateIdempotencyKeyException.class);
		assertThatThrownBy(() -> settle(bank, ids, new long[] {10, 10}, settlePrefix))
				.isInstanceOf(DuplicateIdempotencyKeyException.class);

		assertThat(entryCount(bank.bankId())).isEqualTo(entries);
		assertThat(accountCount(bank.bankId())).isEqualTo(accountRows);
		assertThat(balance(bank.cashReserveAccountId())).isEqualTo(reserve);
		assertThat(batches.balancesOf(ids)).containsExactly(490, 490);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void shortfallOnAnUnmanagedBankRollsTheBatchBack() {
		BankAccounts bank = fixtures.newBank(1, "EGP");
		long[] ids = open(bank, new long[] {500, 500}, prefix()).accountIds();
		ledger.post(NewEntry.of(bank.bankId(), EntryKind.CAPITAL, "drain-" + LedgerFixtures.uniqueKey(), "test",
				new NewPosting(bank.equityAccountId(), Money.of(401, "EGP")),
				new NewPosting(bank.cashReserveAccountId(), Money.of(-401, "EGP"))));
		long entries = entryCount(bank.bankId());

		// reserve 600: the first request is flushed, the second cannot be, and the whole transaction rolls back
		assertThatThrownBy(() -> settle(bank, ids, new long[] {500, 500}, prefix()))
				.isInstanceOf(InsufficientLiquidityException.class);

		assertThat(entryCount(bank.bankId())).isEqualTo(entries);
		assertThat(batches.balancesOf(ids)).containsExactly(500, 500);
		assertThat(balance(bank.cashReserveAccountId())).isEqualTo(600);
	}

	@Test
	void largeBatchesStayWithinTheParameterLimitsAndAreTimed() {
		BankAccounts bank = fixtures.newBank(1_000, "EGP");
		long[] opening = new long[100_000];
		Arrays.fill(opening, 1_000);

		long start = System.nanoTime();
		long[] ids = open(bank, opening, prefix()).accountIds();
		System.out.println("M3_METRIC batch_open_100k_ms=" + (System.nanoTime() - start) / 1_000_000);

		long[] subset = Arrays.copyOf(ids, 20_000);
		long[] amounts = new long[20_000];
		Arrays.fill(amounts, 400);
		start = System.nanoTime();
		BatchWithdrawalResult r = settle(bank, subset, amounts, prefix());
		System.out.println("M3_METRIC batch_settle_20k_ms=" + (System.nanoTime() - start) / 1_000_000);

		assertThat(r.settledCount()).isEqualTo(20_000);
		assertThat(r.settledMinor()).isEqualTo(8_000_000);
		assertThat(balance(bank.cashReserveAccountId())).isEqualTo(1_000 + 100_000_000 - 8_000_000);
		assertThat(batches.balancesOf(subset)).containsOnly(600L);
	}
}
