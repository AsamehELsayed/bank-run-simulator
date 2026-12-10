package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** Proves the V6 schema changes with plain SQL only. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LedgerSchemaV6Tests {

	private static final String CHECK_VIOLATION = "23514";
	private static final String UNIQUE_VIOLATION = "23505";

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private TransactionTemplate tx;

	@Test
	void newEntryKindsInsert() {
		long bank = newBank();
		long a = newAccount(bank, "CASH_RESERVE");
		long b = newAccount(bank, "HQLA_L1");
		for (String kind : new String[] {"ASSET_PURCHASE", "ASSET_SALE", "CB_LOAN", "FIRE_SALE"}) {
			assertThatCode(() -> tx.executeWithoutResult(s -> {
				long id = newEntry(bank, kind);
				newPosting(id, a, 10);
				newPosting(id, b, -10);
			})).doesNotThrowAnyException();
		}
	}

	@Test
	void unknownEntryKindFails() {
		long bank = newBank();

		assertThatThrownBy(() -> newEntry(bank, "FOO"))
				.satisfies(e -> {
					assertThat(sqlState(e)).isEqualTo(CHECK_VIOLATION);
					assertThat(e).hasStackTraceContaining("ck_journal_entry_kind");
				});
	}

	@Test
	void cbPenaltyExpenseAccountInsertsAndUnknownTypeFails() {
		long bank = newBank();

		assertThatCode(() -> newAccount(bank, "CB_PENALTY_EXPENSE")).doesNotThrowAnyException();
		assertThatThrownBy(() -> newAccount(bank, "NOPE"))
				.satisfies(e -> {
					assertThat(sqlState(e)).isEqualTo(CHECK_VIOLATION);
					assertThat(e).hasStackTraceContaining("ck_account_type");
				});
	}

	@Test
	void treasurySingletonIndexRejectsSecondAccountOfSameType() {
		long bank = newBank();
		for (String type : new String[] {"HQLA_L1", "HQLA_L2A", "LOANS", "CB_BORROWING", "FIRE_SALE_LOSS",
				"CB_PENALTY_EXPENSE"}) {
			newAccount(bank, type);
			assertThatThrownBy(() -> newAccount(bank, type))
					.satisfies(e -> {
						assertThat(sqlState(e)).isEqualTo(UNIQUE_VIOLATION);
						assertThat(e).hasStackTraceContaining("ux_account_bank_singleton_treasury");
					});
		}
	}

	@Test
	void customerDepositAccountsStayUnlimited() {
		long bank = newBank();

		assertThatCode(() -> {
			newAccount(bank, "CUSTOMER_DEPOSIT");
			newAccount(bank, "CUSTOMER_DEPOSIT");
		}).doesNotThrowAnyException();
	}

	@Test
	void rejectReasonIsConstrained() {
		long bank = newBank();
		long acc = newAccount(bank, "CUSTOMER_DEPOSIT");

		assertThatCode(() -> insertRejected(acc, "BANK_FAILED")).doesNotThrowAnyException();
		assertThatCode(() -> insertRejected(acc, "INSUFFICIENT_FUNDS")).doesNotThrowAnyException();
		assertThatThrownBy(() -> insertRejected(acc, "X"))
				.satisfies(e -> {
					assertThat(sqlState(e)).isEqualTo(CHECK_VIOLATION);
					assertThat(e).hasStackTraceContaining("ck_withdrawal_request_reject_reason");
				});
	}

	private long newBank() {
		return jdbc.queryForObject("INSERT INTO bank (name, currency) VALUES (?, 'EGP') RETURNING id", Long.class,
				"bank-" + UUID.randomUUID());
	}

	private long newAccount(long bankId, String type) {
		return jdbc.queryForObject(
				"INSERT INTO account (bank_id, type, currency) VALUES (?, ?, 'EGP') RETURNING id", Long.class,
				bankId, type);
	}

	private long newEntry(long bankId, String kind) {
		return jdbc.queryForObject("INSERT INTO journal_entry (bank_id, kind, idempotency_key, created_by) "
				+ "VALUES (?, ?, ?, 'test') RETURNING id", Long.class, bankId, kind, "je-" + UUID.randomUUID());
	}

	private void newPosting(long entryId, long accountId, long amountMinor) {
		jdbc.update("INSERT INTO posting (entry_id, account_id, amount_minor, currency) VALUES (?, ?, ?, 'EGP')",
				entryId, accountId, amountMinor);
	}

	private void insertRejected(long accountId, String reason) {
		jdbc.update("INSERT INTO withdrawal_request (account_id, amount_minor, currency, status, reject_reason, "
				+ "idempotency_key) VALUES (?, 100, 'EGP', 'REJECTED', ?, ?)", accountId, reason,
				"wd-" + UUID.randomUUID());
	}

	private static String sqlState(Throwable t) {
		for (Throwable c = t; c != null; c = c.getCause()) {
			if (c instanceof SQLException sql) {
				return sql.getSQLState();
			}
			if (c.getCause() == c) {
				break;
			}
		}
		throw new AssertionError("no SQLException in cause chain of " + t, t);
	}
}
