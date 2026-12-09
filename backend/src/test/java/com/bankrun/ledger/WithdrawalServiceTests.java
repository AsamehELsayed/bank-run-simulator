package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.CurrencyMismatchException;
import com.bankrun.common.Money;
import com.bankrun.ledger.internal.WithdrawalDecision;
import com.bankrun.ledger.internal.WithdrawalDecision.Outcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

/** WithdrawalService against a real PostgreSQL. Each test uses its own bank and unique keys. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@RecordApplicationEvents
class WithdrawalServiceTests {

	@Autowired
	private WithdrawalService withdrawals;

	@Autowired
	private LedgerService ledger;

	@Autowired
	private AccountService accounts;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private ApplicationEvents events;

	private LedgerFixtures fixtures;

	@BeforeEach
	void setUp() {
		fixtures = new LedgerFixtures(accounts);
	}

	private static Money egp(long minor) {
		return Money.of(minor, "EGP");
	}

	private long balance(long accountId) {
		return ledger.balanceOf(accountId).balance().amountMinor();
	}

	private long withdrawalEntries(long bankId) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM journal_entry WHERE bank_id = ? AND kind = 'WITHDRAWAL'",
				Long.class, bankId);
	}

	private long requestRows(long accountId) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM withdrawal_request WHERE account_id = ?", Long.class,
				accountId);
	}

	private long settledEventsFor(long accountId) {
		return events.stream(WithdrawalSettled.class).filter(e -> e.accountId() == accountId).count();
	}

	private static WithdrawalCommand cmd(long account, long minor, String key) {
		return new WithdrawalCommand(account, egp(minor), key, "tester");
	}

	private static WithdrawalResult ignoringReplayed(WithdrawalResult r) {
		return r.withReplayed(false);
	}

	@Test
	void settlesAndPublishesOneEvent() {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 5_000);
		String key = LedgerFixtures.uniqueKey();

		WithdrawalResult r = withdrawals.withdraw(cmd(customer, 1_200, key));

		assertThat(r.status()).isEqualTo(WithdrawalStatus.SETTLED);
		assertThat(r.replayed()).isFalse();
		assertThat(r.rejectReason()).isNull();
		assertThat(r.amount()).isEqualTo(egp(1_200));
		assertThat(r.balanceAfter()).isEqualTo(egp(3_800));
		assertThat(r.journalEntryId()).isNotNull();
		assertThat(r.requestedAt()).isNotNull();
		assertThat(r.settledAt()).isNotNull();
		assertThat(balance(customer)).isEqualTo(3_800);
		assertThat(balance(bank.cashReserveAccountId())).isEqualTo(10_000 + 5_000 - 1_200);
		assertThat(withdrawalEntries(bank.bankId())).isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT created_by FROM journal_entry WHERE id = ?", String.class,
				r.journalEntryId())).isEqualTo("tester");
		assertThat(jdbc.queryForObject("SELECT idempotency_key FROM journal_entry WHERE id = ?", String.class,
				r.journalEntryId())).isEqualTo("withdrawal:" + key);

		var published = events.stream(WithdrawalSettled.class).filter(e -> e.accountId() == customer).toList();
		assertThat(published).hasSize(1);
		WithdrawalSettled e = published.get(0);
		assertThat(e.withdrawalId()).isEqualTo(r.withdrawalId());
		assertThat(e.bankId()).isEqualTo(bank.bankId());
		assertThat(e.journalEntryId()).isEqualTo(r.journalEntryId());
		assertThat(e.amountMinor()).isEqualTo(1_200);
		assertThat(e.currency()).isEqualTo("EGP");
		assertThat(e.settledAt()).isEqualTo(r.settledAt());
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void insufficientFundsPersistsRejectedRow() {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 500);

		WithdrawalResult r = withdrawals.withdraw(cmd(customer, 501, LedgerFixtures.uniqueKey()));

		assertThat(r.status()).isEqualTo(WithdrawalStatus.REJECTED);
		assertThat(r.rejectReason()).isEqualTo(RejectReason.INSUFFICIENT_FUNDS);
		assertThat(r.journalEntryId()).isNull();
		assertThat(r.balanceAfter()).isNull();
		assertThat(r.settledAt()).isNull();
		assertThat(r.replayed()).isFalse();
		assertThat(requestRows(customer)).isEqualTo(1);
		assertThat(withdrawalEntries(bank.bankId())).isZero();
		assertThat(balance(customer)).isEqualTo(500);
		assertThat(settledEventsFor(customer)).isZero();
	}

	@Test
	void exactBalanceCanBeWithdrawn() {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 500);

		WithdrawalResult r = withdrawals.withdraw(cmd(customer, 500, LedgerFixtures.uniqueKey()));

		assertThat(r.status()).isEqualTo(WithdrawalStatus.SETTLED);
		assertThat(r.balanceAfter()).isEqualTo(egp(0));
	}

	@Test
	void replayOfSettledReturnsSameResult() {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 5_000);
		String key = LedgerFixtures.uniqueKey();
		WithdrawalResult first = withdrawals.withdraw(cmd(customer, 700, key));

		WithdrawalResult again = withdrawals.withdraw(cmd(customer, 700, key));

		assertThat(again.replayed()).isTrue();
		assertThat(ignoringReplayed(again)).isEqualTo(ignoringReplayed(first));
		assertThat(requestRows(customer)).isEqualTo(1);
		assertThat(withdrawalEntries(bank.bankId())).isEqualTo(1);
		assertThat(settledEventsFor(customer)).isEqualTo(1);
		assertThat(balance(customer)).isEqualTo(4_300);
	}

	@Test
	void replayOfRejectedReturnsSameResult() {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 100);
		String key = LedgerFixtures.uniqueKey();
		WithdrawalResult first = withdrawals.withdraw(cmd(customer, 400, key));

		// even after a top-up the same key keeps its REJECTED result
		accounts.deposit(customer, egp(1_000), LedgerFixtures.uniqueKey());
		WithdrawalResult again = withdrawals.withdraw(cmd(customer, 400, key));

		assertThat(first.status()).isEqualTo(WithdrawalStatus.REJECTED);
		assertThat(again.replayed()).isTrue();
		assertThat(ignoringReplayed(again)).isEqualTo(ignoringReplayed(first));
		assertThat(requestRows(customer)).isEqualTo(1);
		assertThat(withdrawalEntries(bank.bankId())).isZero();
	}

	@Test
	void sameKeyDifferentAmountIsRejectedAsReuse() {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 5_000);
		String key = LedgerFixtures.uniqueKey();
		withdrawals.withdraw(cmd(customer, 700, key));

		assertThatThrownBy(() -> withdrawals.withdraw(cmd(customer, 701, key)))
				.isInstanceOf(IdempotencyKeyReusedException.class);
		assertThat(withdrawalEntries(bank.bankId())).isEqualTo(1);
		assertThat(balance(customer)).isEqualTo(4_300);
	}

	@Test
	void sameKeyOnDifferentAccountIsRejectedAsReuse() {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long a = fixtures.newFundedCustomer(bank, 5_000);
		long b = fixtures.newFundedCustomer(bank, 5_000);
		String key = LedgerFixtures.uniqueKey();
		withdrawals.withdraw(cmd(a, 700, key));

		assertThatThrownBy(() -> withdrawals.withdraw(cmd(b, 700, key)))
				.isInstanceOf(IdempotencyKeyReusedException.class);
		assertThat(requestRows(b)).isZero();
		assertThat(balance(b)).isEqualTo(5_000);
	}

	@Test
	void unknownAccountPersistsNothing() {
		String key = LedgerFixtures.uniqueKey();
		long missing = Long.MAX_VALUE - 1;

		assertThatThrownBy(() -> withdrawals.withdraw(cmd(missing, 100, key)))
				.isInstanceOf(AccountNotFoundException.class);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM withdrawal_request WHERE idempotency_key = ?",
				Long.class, key)).isZero();
	}

	@Test
	void nonDepositAccountIsNotWithdrawable() {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		String key = LedgerFixtures.uniqueKey();

		assertThatThrownBy(() -> withdrawals.withdraw(cmd(bank.cashReserveAccountId(), 100, key)))
				.isInstanceOf(AccountNotWithdrawableException.class);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM withdrawal_request WHERE idempotency_key = ?",
				Long.class, key)).isZero();
		assertThat(balance(bank.cashReserveAccountId())).isEqualTo(10_000);
	}

	@Test
	void currencyMismatchPersistsNothing() {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 5_000);
		String key = LedgerFixtures.uniqueKey();

		assertThatThrownBy(() -> withdrawals.withdraw(
				new WithdrawalCommand(customer, Money.of(100, "USD"), key, "tester")))
				.isInstanceOf(CurrencyMismatchException.class);
		assertThat(requestRows(customer)).isZero();
		assertThat(balance(customer)).isEqualTo(5_000);
	}

	@Test
	void reserveShortfallThrowsPersistsNothingAndKeyIsRetryableAfterFunding() {
		BankAccounts bank = fixtures.newBank(1_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 500); // reserve 1500, customer 500
		// move 1400 of the reserve to equity: reserve 100 < 300 <= customer 500
		ledger.post(NewEntry.of(bank.bankId(), EntryKind.CAPITAL, "drain:" + LedgerFixtures.uniqueKey(), "tester",
				new NewPosting(bank.cashReserveAccountId(), egp(-1_400)),
				new NewPosting(bank.equityAccountId(), egp(1_400))));
		assertThat(balance(bank.cashReserveAccountId())).isEqualTo(100);
		String key = LedgerFixtures.uniqueKey();

		assertThatThrownBy(() -> withdrawals.withdraw(cmd(customer, 300, key)))
				.isInstanceOf(InsufficientLiquidityException.class);
		assertThat(requestRows(customer)).isZero();
		assertThat(withdrawalEntries(bank.bankId())).isZero();
		assertThat(balance(customer)).isEqualTo(500);
		assertThat(settledEventsFor(customer)).isZero();

		ledger.post(NewEntry.of(bank.bankId(), EntryKind.CAPITAL, "refill:" + LedgerFixtures.uniqueKey(), "tester",
				new NewPosting(bank.cashReserveAccountId(), egp(1_400)),
				new NewPosting(bank.equityAccountId(), egp(-1_400))));
		WithdrawalResult r = withdrawals.withdraw(cmd(customer, 300, key));

		assertThat(r.status()).isEqualTo(WithdrawalStatus.SETTLED);
		assertThat(r.replayed()).isFalse();
		assertThat(balance(customer)).isEqualTo(200);
	}

	@Test
	void decisionChecksCustomerFundsBeforeLiquidity() {
		assertThat(WithdrawalDecision.decide(egp(500), egp(1_000), egp(500))).isEqualTo(Outcome.APPROVE);
		assertThat(WithdrawalDecision.decide(egp(499), egp(1_000), egp(500)))
				.isEqualTo(Outcome.REJECT_INSUFFICIENT_FUNDS);
		assertThat(WithdrawalDecision.decide(egp(500), egp(499), egp(500))).isEqualTo(Outcome.LIQUIDITY_SHORTFALL);
		assertThat(WithdrawalDecision.decide(egp(100), egp(50), egp(500)))
				.isEqualTo(Outcome.REJECT_INSUFFICIENT_FUNDS);
	}

	@Test
	void invalidKeysAreRejected() {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 5_000);

		for (String bad : new String[] {null, "", "   ", "a".repeat(256), "has space", "café", "tab\tkey"}) {
			assertThatThrownBy(() -> withdrawals.withdraw(cmd(customer, 100, bad)))
					.as("key [%s]", bad)
					.isInstanceOf(InvalidIdempotencyKeyException.class);
		}
		assertThat(requestRows(customer)).isZero();
		// boundary: 255 chars is the longest client key
		assertThat(withdrawals.withdraw(cmd(customer, 100, "k".repeat(255))).status())
				.isEqualTo(WithdrawalStatus.SETTLED);
	}

	@Test
	void journalKeyTakenByAnotherEntryWithoutRequestRowIsKeyReused() {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 5_000);
		String key = LedgerFixtures.uniqueKey();
		ledger.post(NewEntry.of(bank.bankId(), EntryKind.CAPITAL, "withdrawal:" + key, "tester",
				new NewPosting(bank.cashReserveAccountId(), egp(100)),
				new NewPosting(bank.equityAccountId(), egp(100).negate())));

		assertThatThrownBy(() -> withdrawals.withdraw(cmd(customer, 100, key)))
				.isInstanceOf(IdempotencyKeyReusedException.class);

		assertThat(requestRows(customer)).isZero();
		assertThat(withdrawalEntries(bank.bankId())).isZero();
		assertThat(balance(customer)).isEqualTo(5_000);
	}
}
