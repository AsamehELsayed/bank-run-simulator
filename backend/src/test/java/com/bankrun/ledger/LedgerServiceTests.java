package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.CurrencyMismatchException;
import com.bankrun.common.Money;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

/** Behaviour of the JDBC ledger against a real PostgreSQL. Each test uses its own bank; nothing is deleted. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LedgerServiceTests {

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

	private static Money egp(long minor) {
		return Money.of(minor, "EGP");
	}

	private long balance(long accountId) {
		return ledger.balanceOf(accountId).balance().amountMinor();
	}

	private long entryCount(long bankId) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM journal_entry WHERE bank_id = ?", Long.class, bankId);
	}

	private long postingCount(long bankId) {
		return jdbc.queryForObject(
				"SELECT COUNT(*) FROM posting p JOIN account a ON a.id = p.account_id WHERE a.bank_id = ?",
				Long.class, bankId);
	}

	private NewEntry withdrawal(BankAccounts bank, long customer, long amount, String key) {
		return NewEntry.of(bank.bankId(), EntryKind.WITHDRAWAL, key, "test",
				new NewPosting(customer, egp(amount)),
				new NewPosting(bank.cashReserveAccountId(), egp(-amount)));
	}

	@Test
	void openBankAndDepositGiveNaturalPositiveBalances() {
		BankAccounts bank = fixtures.newBank(1_000_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000);

		assertThat(balance(customer)).isEqualTo(50_000);
		assertThat(balance(bank.cashReserveAccountId())).isEqualTo(1_050_000);
		assertThat(balance(bank.equityAccountId())).isEqualTo(1_000_000);
		assertThat(ledger.balanceOf(customer).balance()).isEqualTo(egp(50_000));
		assertThat(ledger.balanceOf(bank.equityAccountId()).allowNegative()).isTrue();
		assertThat(ledger.balanceOf(customer).allowNegative()).isFalse();
		assertThat(accounts.cashReserveOf(bank.bankId())).isEqualTo(bank.cashReserveAccountId());
		assertThat(accounts.findAccount(customer)).get()
				.satisfies(v -> {
					assertThat(v.type()).isEqualTo(AccountType.CUSTOMER_DEPOSIT);
					assertThat(v.bankId()).isEqualTo(bank.bankId());
				});
		assertThat(accounts.findAccount(Long.MAX_VALUE)).isEmpty();
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void postWithdrawalReturnsBalancesAfterAndUpdatesProjection() {
		BankAccounts bank = fixtures.newBank(1_000_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000);

		PostedEntry posted = ledger.post(withdrawal(bank, customer, 20_000, LedgerFixtures.uniqueKey()));

		assertThat(posted.entryId()).isPositive();
		assertThat(posted.occurredAt()).isNotNull();
		assertThat(posted.balancesAfter()).containsExactlyInAnyOrderEntriesOf(Map.of(
				customer, egp(30_000),
				bank.cashReserveAccountId(), egp(1_030_000)));
		assertThat(balance(customer)).isEqualTo(30_000);
		assertThat(balance(bank.cashReserveAccountId())).isEqualTo(1_030_000);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void duplicateJournalKeyThrowsAndLeavesNoPartialRows() {
		BankAccounts bank = fixtures.newBank(1_000_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000);
		String key = LedgerFixtures.uniqueKey();
		ledger.post(withdrawal(bank, customer, 10_000, key));
		long entries = entryCount(bank.bankId());
		long postings = postingCount(bank.bankId());

		assertThatThrownBy(() -> ledger.post(withdrawal(bank, customer, 10_000, key)))
				.isInstanceOfSatisfying(DuplicateIdempotencyKeyException.class,
						e -> assertThat(e.idempotencyKey()).isEqualTo(key));

		assertThat(entryCount(bank.bankId())).isEqualTo(entries);
		assertThat(postingCount(bank.bankId())).isEqualTo(postings);
		assertThat(balance(customer)).isEqualTo(40_000);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void duplicateDepositKeyIsRejectedAndNotAppliedTwice() {
		BankAccounts bank = fixtures.newBank(1_000_000, "EGP");
		long customer = accounts.openCustomerDepositAccount(bank.bankId(), 7L);
		String key = LedgerFixtures.uniqueKey();
		accounts.deposit(customer, egp(1_000), key);

		assertThatThrownBy(() -> accounts.deposit(customer, egp(1_000), key))
				.isInstanceOf(DuplicateIdempotencyKeyException.class);
		assertThat(balance(customer)).isEqualTo(1_000);
		assertThat(accounts.findAccount(customer)).get().extracting(AccountView::customerId).isEqualTo(7L);
	}

	@Test
	void overdraftIsRejectedAndRolledBack() {
		BankAccounts bank = fixtures.newBank(1_000_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000);
		long entries = entryCount(bank.bankId());
		long postings = postingCount(bank.bankId());
		String key = LedgerFixtures.uniqueKey();

		assertThatThrownBy(() -> ledger.post(withdrawal(bank, customer, 50_001, key)))
				.isInstanceOfSatisfying(InsufficientFundsException.class,
						e -> assertThat(e.accountId()).isEqualTo(customer));

		assertThat(balance(customer)).isEqualTo(50_000);
		assertThat(balance(bank.cashReserveAccountId())).isEqualTo(1_050_000);
		assertThat(entryCount(bank.bankId())).isEqualTo(entries);
		assertThat(postingCount(bank.bankId())).isEqualTo(postings);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM journal_entry WHERE idempotency_key = ?",
				Long.class, key)).isZero();
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void exactBalanceCanBeWithdrawnLeavingZero() {
		BankAccounts bank = fixtures.newBank(1_000_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000);

		ledger.post(withdrawal(bank, customer, 50_000, LedgerFixtures.uniqueKey()));

		assertThat(balance(customer)).isZero();
	}

	@Test
	void equityMayGoNegative() {
		BankAccounts bank = fixtures.newBank(1_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 0);

		// Dr EQUITY +2000, Cr customer -2000: equity natural = 1000 - 2000 = -1000 (allowed), customer +2000
		ledger.post(NewEntry.of(bank.bankId(), EntryKind.CAPITAL, LedgerFixtures.uniqueKey(), "test",
				new NewPosting(bank.equityAccountId(), egp(2_000)),
				new NewPosting(customer, egp(-2_000))));

		assertThat(balance(bank.equityAccountId())).isEqualTo(-1_000);
		assertThat(balance(customer)).isEqualTo(2_000);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void unknownAccountThrowsAccountNotFound() {
		BankAccounts bank = fixtures.newBank(1_000_000, "EGP");
		long missing = Long.MAX_VALUE - 1;

		assertThatThrownBy(() -> ledger.post(NewEntry.of(bank.bankId(), EntryKind.WITHDRAWAL,
				LedgerFixtures.uniqueKey(), "test",
				new NewPosting(missing, egp(100)),
				new NewPosting(bank.cashReserveAccountId(), egp(-100)))))
				.isInstanceOfSatisfying(AccountNotFoundException.class,
						e -> assertThat(e.accountId()).isEqualTo(missing));
		assertThatThrownBy(() -> ledger.balanceOf(missing)).isInstanceOf(AccountNotFoundException.class);
		assertThat(balance(bank.cashReserveAccountId())).isEqualTo(1_000_000);
	}

	@Test
	void accountOfAnotherBankIsRejected() {
		BankAccounts bank = fixtures.newBank(1_000_000, "EGP");
		BankAccounts other = fixtures.newBank(1_000_000, "EGP");
		long foreign = fixtures.newFundedCustomer(other, 10_000);

		assertThatThrownBy(() -> ledger.post(withdrawal(bank, foreign, 100, LedgerFixtures.uniqueKey())))
				.isInstanceOf(InvalidEntryException.class);
		assertThat(balance(foreign)).isEqualTo(10_000);
	}

	@Test
	void currencyMismatchWithAccountIsRejected() {
		BankAccounts bank = fixtures.newBank(1_000_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000);

		assertThatThrownBy(() -> ledger.post(NewEntry.of(bank.bankId(), EntryKind.WITHDRAWAL,
				LedgerFixtures.uniqueKey(), "test",
				new NewPosting(customer, Money.of(100, "USD")),
				new NewPosting(bank.cashReserveAccountId(), Money.of(-100, "USD")))))
				.isInstanceOf(CurrencyMismatchException.class);
		assertThat(balance(customer)).isEqualTo(50_000);

		assertThatThrownBy(() -> accounts.deposit(customer, Money.of(100, "USD"), LedgerFixtures.uniqueKey()))
				.isInstanceOf(CurrencyMismatchException.class);
	}

	@Test
	void capitalAndDepositAmountsMustBePositive() {
		assertThatThrownBy(() -> accounts.openBank("b", egp(0), LedgerFixtures.uniqueKey()))
				.isInstanceOf(InvalidEntryException.class);
		assertThatThrownBy(() -> accounts.openBank("b", egp(-5), LedgerFixtures.uniqueKey()))
				.isInstanceOf(InvalidEntryException.class);
		BankAccounts bank = fixtures.newBank(1_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 0);
		assertThatThrownBy(() -> accounts.deposit(customer, egp(0), LedgerFixtures.uniqueKey()))
				.isInstanceOf(InvalidEntryException.class);
		assertThatThrownBy(() -> accounts.deposit(customer, egp(-1), LedgerFixtures.uniqueKey()))
				.isInstanceOf(InvalidEntryException.class);
		assertThatThrownBy(() -> accounts.deposit(bank.cashReserveAccountId(), egp(1), LedgerFixtures.uniqueKey()))
				.isInstanceOf(InvalidEntryException.class);
	}

	@Test
	void duplicateOpenBankKeyRollsBackTheWholeBank() {
		String key = LedgerFixtures.uniqueKey();
		accounts.openBank("first", egp(1_000), key);
		Long banksBefore = jdbc.queryForObject("SELECT COUNT(*) FROM bank", Long.class);

		assertThatThrownBy(() -> accounts.openBank("second", egp(1_000), key))
				.isInstanceOf(DuplicateIdempotencyKeyException.class);

		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bank", Long.class)).isEqualTo(banksBefore);
	}

	@Test
	void reconcileIsCleanAfterAMixedSequence() {
		BankAccounts bank = fixtures.newBank(5_000_000, "EGP");
		long a = fixtures.newFundedCustomer(bank, 100_000);
		long b = fixtures.newFundedCustomer(bank, 250_000);
		ledger.post(withdrawal(bank, a, 30_000, LedgerFixtures.uniqueKey()));
		accounts.deposit(b, egp(5_000), LedgerFixtures.uniqueKey());
		ledger.post(withdrawal(bank, b, 255_000, LedgerFixtures.uniqueKey()));

		ReconciliationReport report = ledger.reconcile(bank.bankId());

		assertThat(report.clean()).isTrue();
		assertThat(report.trialBalanceMinor()).isZero();
		assertThat(report.unbalancedEntryIds()).isEmpty();
		assertThat(report.driftedAccountIds()).isEmpty();
		assertThat(balance(a)).isEqualTo(70_000);
		assertThat(balance(b)).isZero();
		// accounting equation in natural signs: cash = customer deposits + equity
		assertThat(balance(bank.cashReserveAccountId()))
				.isEqualTo(Math.addExact(Math.addExact(balance(a), balance(b)), balance(bank.equityAccountId())));
	}

	@Test
	void reconcileDetectsProjectionDrift() {
		BankAccounts bank = fixtures.newBank(1_000_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 10_000);
		// account_balance is the only mutable table: corrupt it directly to prove reconcile notices
		jdbc.update("UPDATE account_balance SET balance_minor = balance_minor + 1 WHERE account_id = ?", customer);

		ReconciliationReport report = ledger.reconcile(bank.bankId());

		assertThat(report.clean()).isFalse();
		assertThat(report.driftedAccountIds()).containsExactly(customer);
		assertThat(report.trialBalanceMinor()).isZero();

		jdbc.update("UPDATE account_balance SET balance_minor = balance_minor - 1 WHERE account_id = ?", customer);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void lockBalancesWithoutTransactionThrows() {
		BankAccounts bank = fixtures.newBank(1_000_000, "EGP");

		assertThatThrownBy(() -> ledger.lockBalances(List.of(bank.cashReserveAccountId())))
				.isInstanceOf(IllegalTransactionStateException.class);
	}

	@Test
	void lockBalancesInsideTransactionReturnsRowsAndRejectsMissingIds() {
		BankAccounts bank = fixtures.newBank(1_000_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 10_000);

		Map<Long, AccountBalance> locked = tx.execute(s ->
				ledger.lockBalances(List.of(customer, bank.cashReserveAccountId(), customer)));

		assertThat(locked).containsOnlyKeys(customer, bank.cashReserveAccountId());
		assertThat(locked.get(customer).balance()).isEqualTo(egp(10_000));
		assertThatThrownBy(() -> tx.execute(s -> ledger.lockBalances(List.of(customer, Long.MAX_VALUE - 1))))
				.isInstanceOf(AccountNotFoundException.class);
	}

	@Test
	void nullOrInvalidKeysAreRejectedByOpenBankAndDeposit() {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 0);

		for (String bad : new String[] {null, "", "   ", "a".repeat(256), "has space", "café"}) {
			assertThatThrownBy(() -> accounts.openBank("bank-" + LedgerFixtures.uniqueKey(), egp(100), bad))
					.as("openBank key [%s]", bad)
					.isInstanceOf(InvalidIdempotencyKeyException.class);
			assertThatThrownBy(() -> accounts.deposit(customer, egp(100), bad))
					.as("deposit key [%s]", bad)
					.isInstanceOf(InvalidIdempotencyKeyException.class);
		}
		assertThat(balance(customer)).isZero();
		assertThat(jdbc.queryForObject(
				"SELECT COUNT(*) FROM journal_entry WHERE idempotency_key IN ('capital:null', 'deposit:null')",
				Long.class)).isZero();
	}
}
