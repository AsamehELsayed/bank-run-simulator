package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** BalanceSheet / DepositExposure read API and openBankAccount against a real PostgreSQL. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class BalanceSheetQueryTests {

	@Autowired
	private LedgerService ledger;

	@Autowired
	private AccountService accounts;

	private LedgerFixtures fixtures;

	@BeforeEach
	void setUp() {
		fixtures = new LedgerFixtures(accounts);
	}

	private static Money egp(long minor) {
		return Money.of(minor, "EGP");
	}

	@Test
	void m1BankWithDepositsIsBalancedAndEquityEqualsCapital() {
		BankAccounts bank = fixtures.newBank(2000, "EGP");
		fixtures.newFundedCustomer(bank, 500);
		fixtures.newFundedCustomer(bank, 4500);

		BalanceSheet sheet = ledger.balanceSheet(bank.bankId());

		assertThat(sheet.total(AccountType.CASH_RESERVE)).isEqualTo(egp(7000));
		assertThat(sheet.total(AccountType.CUSTOMER_DEPOSIT)).isEqualTo(egp(5000));
		assertThat(sheet.total(AccountType.HQLA_L1)).isEqualTo(egp(0));
		assertThat(sheet.assets()).isEqualTo(egp(7000));
		assertThat(sheet.liabilities()).isEqualTo(egp(5000));
		assertThat(sheet.equity()).isEqualTo(egp(2000));
		assertThat(sheet.balanced()).isTrue();
	}

	@Test
	void newKindsReduceNetEquityByLossesAndPenalties() {
		BankAccounts bank = fixtures.newBank(2000, "EGP");
		long l1 = accounts.openBankAccount(bank.bankId(), AccountType.HQLA_L1);
		long loss = accounts.openBankAccount(bank.bankId(), AccountType.FIRE_SALE_LOSS);
		long penalty = accounts.openBankAccount(bank.bankId(), AccountType.CB_PENALTY_EXPENSE);
		long cbBorrowing = accounts.openBankAccount(bank.bankId(), AccountType.CB_BORROWING);
		long cash = bank.cashReserveAccountId();

		// buy 1000 of L1 with cash
		ledger.post(NewEntry.of(bank.bankId(), EntryKind.ASSET_PURCHASE, LedgerFixtures.uniqueKey(), "test",
				new NewPosting(l1, egp(1000)), new NewPosting(cash, egp(-1000))));
		// sell 400 book of L1 for 360 cash, loss 40
		ledger.post(NewEntry.of(bank.bankId(), EntryKind.ASSET_SALE, LedgerFixtures.uniqueKey(), "test",
				new NewPosting(cash, egp(360)), new NewPosting(loss, egp(40)), new NewPosting(l1, egp(-400))));
		// CB loan 100 with fee 5
		ledger.post(NewEntry.of(bank.bankId(), EntryKind.CB_LOAN, LedgerFixtures.uniqueKey(), "test",
				new NewPosting(cash, egp(100)), new NewPosting(penalty, egp(5)),
				new NewPosting(cbBorrowing, egp(-105))));

		BalanceSheet sheet = ledger.balanceSheet(bank.bankId());

		assertThat(sheet.total(AccountType.HQLA_L1)).isEqualTo(egp(600));
		assertThat(sheet.total(AccountType.FIRE_SALE_LOSS)).isEqualTo(egp(40));
		assertThat(sheet.total(AccountType.CB_PENALTY_EXPENSE)).isEqualTo(egp(5));
		assertThat(sheet.total(AccountType.CB_BORROWING)).isEqualTo(egp(105));
		assertThat(sheet.equity()).isEqualTo(egp(2000 - 40 - 5));
		assertThat(sheet.balanced()).isTrue();
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void depositExposureSplitsPerAccountAgainstTheCap() {
		BankAccounts bank = fixtures.newBank(2000, "EGP");
		fixtures.newFundedCustomer(bank, 500);
		fixtures.newFundedCustomer(bank, 4500);
		fixtures.newFundedCustomer(bank, 10000);

		DepositExposure exposure = ledger.depositExposure(bank.bankId(), egp(1000));

		assertThat(exposure.total()).isEqualTo(egp(15000));
		assertThat(exposure.insured()).isEqualTo(egp(2500));
		assertThat(exposure.uninsured()).isEqualTo(egp(12500));
		assertThat(exposure.accounts()).isEqualTo(3);
		assertThat(exposure.cap()).isEqualTo(egp(1000));
	}

	@Test
	void depositExposureOfBankWithoutDepositsIsZero() {
		BankAccounts bank = fixtures.newBank(2000, "EGP");

		DepositExposure exposure = ledger.depositExposure(bank.bankId(), egp(1000));

		assertThat(exposure.total()).isEqualTo(egp(0));
		assertThat(exposure.accounts()).isZero();
	}

	@Test
	void positionEqualsBalanceSheetAndDepositExposureReadSeparately() {
		BankAccounts bank = fixtures.newBank(2000, "EGP");
		fixtures.newFundedCustomer(bank, 500);
		fixtures.newFundedCustomer(bank, 4500);
		fixtures.newFundedCustomer(bank, 10000);
		accounts.openBankAccount(bank.bankId(), AccountType.HQLA_L1);

		BankPosition position = ledger.position(bank.bankId(), egp(1000));

		assertThat(position.sheet()).isEqualTo(ledger.balanceSheet(bank.bankId()));
		assertThat(position.exposure()).isEqualTo(ledger.depositExposure(bank.bankId(), egp(1000)));
		assertThat(position.exposure().uninsured()).isEqualTo(egp(12500));
	}

	@Test
	void positionOfBankWithoutDepositsHasZeroExposure() {
		BankAccounts bank = fixtures.newBank(2000, "EGP");

		BankPosition position = ledger.position(bank.bankId(), egp(1000));

		assertThat(position.exposure()).isEqualTo(ledger.depositExposure(bank.bankId(), egp(1000)));
		assertThat(position.exposure().accounts()).isZero();
		assertThat(position.sheet()).isEqualTo(ledger.balanceSheet(bank.bankId()));
	}

	@Test
	void positionWithMaximumCapAndNegativeEquityMatchesSeparateReads() {
		BankAccounts bank = fixtures.newBank(2000, "EGP");
		fixtures.newFundedCustomer(bank, 5000);
		// equity may go below zero; take it to -2 against cash
		ledger.post(NewEntry.of(bank.bankId(), EntryKind.ASSET_PURCHASE, LedgerFixtures.uniqueKey(), "test",
				new NewPosting(bank.equityAccountId(), egp(2002)),
				new NewPosting(bank.cashReserveAccountId(), egp(-2002))));
		Money cap = egp(Long.MAX_VALUE);

		BankPosition position = ledger.position(bank.bankId(), cap);

		assertThat(position.sheet().total(AccountType.EQUITY)).isEqualTo(egp(-2));
		assertThat(position.exposure()).isEqualTo(ledger.depositExposure(bank.bankId(), cap));
	}

	@Test
	void unknownBankThrowsInvalidEntry() {
		assertThatThrownBy(() -> ledger.balanceSheet(Long.MAX_VALUE)).isInstanceOf(InvalidEntryException.class);
		assertThatThrownBy(() -> ledger.depositExposure(Long.MAX_VALUE, egp(1)))
				.isInstanceOf(InvalidEntryException.class);
		assertThatThrownBy(() -> ledger.position(Long.MAX_VALUE, egp(1))).isInstanceOf(InvalidEntryException.class);
	}

	@Test
	void positionRejectsCapInAnotherCurrency() {
		BankAccounts bank = fixtures.newBank(2000, "EGP");

		assertThatThrownBy(() -> ledger.position(bank.bankId(), Money.of(1000, "USD")))
				.isInstanceOf(InvalidEntryException.class);
	}

	@Test
	void duplicateTreasuryAccountFailsOnSingletonIndex() {
		BankAccounts bank = fixtures.newBank(2000, "EGP");
		accounts.openBankAccount(bank.bankId(), AccountType.HQLA_L1);

		assertThatThrownBy(() -> accounts.openBankAccount(bank.bankId(), AccountType.HQLA_L1))
				.hasStackTraceContaining("ux_account_bank_singleton_treasury");
	}

	@Test
	void openBankAccountRejectsNonTreasuryTypesAndUnknownBank() {
		BankAccounts bank = fixtures.newBank(2000, "EGP");

		for (AccountType type : new AccountType[] {AccountType.CUSTOMER_DEPOSIT, AccountType.CASH_RESERVE,
				AccountType.EQUITY}) {
			assertThatThrownBy(() -> accounts.openBankAccount(bank.bankId(), type))
					.isInstanceOf(InvalidEntryException.class);
		}
		assertThatThrownBy(() -> accounts.openBankAccount(Long.MAX_VALUE, AccountType.LOANS))
				.isInstanceOf(InvalidEntryException.class);
	}
}
