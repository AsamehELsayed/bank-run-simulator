package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** A lock_timeout (SQLState 55P03) on a ledger statement must surface as a PessimisticLockingFailureException. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LedgerLockTimeoutTests {

	@Autowired
	private LedgerService ledger;

	@Autowired
	private AccountService accounts;

	@Autowired
	private DataSource dataSource;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private TransactionTemplate tx;

	@Test
	void lockBalancesAndPostFailWithPessimisticLockingFailureAndPersistNothing() throws Exception {
		LedgerFixtures fixtures = new LedgerFixtures(accounts);
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000L);
		long entriesBefore = entryCount(bank.bankId());

		try (Connection holder = dataSource.getConnection()) {
			holder.setAutoCommit(false);
			try (PreparedStatement lock = holder.prepareStatement(
					"SELECT balance_minor FROM account_balance WHERE account_id = ? FOR UPDATE")) {
				lock.setLong(1, customer);
				lock.executeQuery().close();

				assertThatThrownBy(() -> tx.executeWithoutResult(s -> ledger.lockBalances(List.of(customer))))
					.isInstanceOf(PessimisticLockingFailureException.class);

				NewEntry entry = NewEntry.of(bank.bankId(), EntryKind.WITHDRAWAL, LedgerFixtures.uniqueKey(),
						"lock-test", new NewPosting(customer, Money.of(2_500L, "EGP")),
						new NewPosting(bank.cashReserveAccountId(), Money.of(-2_500L, "EGP")));
				assertThatThrownBy(() -> tx.executeWithoutResult(s -> ledger.post(entry)))
					.isInstanceOf(PessimisticLockingFailureException.class);
			}
			finally {
				holder.rollback();
			}
		}

		assertThat(entryCount(bank.bankId())).isEqualTo(entriesBefore);
		assertThat(ledger.balanceOf(customer).balance()).isEqualTo(Money.of(50_000L, "EGP"));
	}

	private long entryCount(long bankId) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM journal_entry WHERE bank_id = ?", Long.class, bankId);
	}
}
