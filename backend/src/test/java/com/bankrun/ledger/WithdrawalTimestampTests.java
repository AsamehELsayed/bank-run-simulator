package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** settled_at and occurred_at are wall-clock time of the write, not the transaction start time. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class WithdrawalTimestampTests {

	private static final Duration TOLERANCE = Duration.ofMillis(50);

	@Autowired
	private WithdrawalService withdrawals;

	@Autowired
	private AccountService accounts;

	@Autowired
	private DataSource dataSource;

	@Autowired
	private JdbcTemplate jdbc;

	@Test
	void settledAtAndOccurredAtAreTakenAfterTheLockWaitNotAtTransactionStart() throws Exception {
		LedgerFixtures fixtures = new LedgerFixtures(accounts);
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 5_000);

		Instant released;
		CompletableFuture<WithdrawalResult> pending;
		try (Connection holder = dataSource.getConnection()) {
			holder.setAutoCommit(false);
			try (PreparedStatement lock = holder.prepareStatement(
					"SELECT balance_minor FROM account_balance WHERE account_id = ? FOR UPDATE")) {
				lock.setLong(1, bank.cashReserveAccountId());
				lock.executeQuery().close();
				pending = CompletableFuture.supplyAsync(() -> withdrawals.withdraw(new WithdrawalCommand(customer,
						Money.of(100, "EGP"), LedgerFixtures.uniqueKey(), "tester")));
				Thread.sleep(1_500);
				try (PreparedStatement clock = holder.prepareStatement("SELECT clock_timestamp()");
						ResultSet rs = clock.executeQuery()) {
					rs.next();
					released = rs.getTimestamp(1).toInstant();
				}
				holder.commit();
			}
		}

		WithdrawalResult result = pending.get();

		assertThat(result.settledAt()).isAfterOrEqualTo(released.minus(TOLERANCE));
		assertThat(result.settledAt()).isAfterOrEqualTo(result.requestedAt());
		assertThat(result.requestedAt()).isBefore(released);
		Instant occurredAt = jdbc.queryForObject("SELECT occurred_at FROM journal_entry WHERE id = ?",
				(rs, i) -> rs.getTimestamp(1).toInstant(), result.journalEntryId());
		assertThat(occurredAt).isAfterOrEqualTo(released.minus(TOLERANCE));
	}
}
