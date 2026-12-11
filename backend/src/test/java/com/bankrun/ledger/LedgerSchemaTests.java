package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.bankrun.TestcontainersConfiguration;

/**
 * Proves the database backstops of the ledger schema (V3, V4) with plain SQL only.
 * Every test creates its own bank and accounts; nothing is ever deleted (triggers forbid it).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LedgerSchemaTests {

	private static final String INVALID_ENTRY = "23514";
	private static final String FK_VIOLATION = "23503";
	private static final String UNIQUE_VIOLATION = "23505";
	private static final String APPEND_ONLY = "55000";

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private TransactionTemplate tx;

	// ---------------------------------------------------------------- journal entry backstops

	@Test
	void balancedTwoPostingEntryCommits() {
		long bank = newBank("EGP");
		long a = newAccount(bank, "CASH_RESERVE", "EGP");
		long b = newAccount(bank, "EQUITY", "EGP");

		long entry = tx.execute(s -> {
			long id = newEntry(bank);
			newPosting(id, a, 1000, "EGP");
			newPosting(id, b, -1000, "EGP");
			return id;
		});

		Long sum = jdbc.queryForObject("SELECT SUM(amount_minor) FROM posting WHERE entry_id = ?", Long.class, entry);
		Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM posting WHERE entry_id = ?", Integer.class, entry);
		assertThat(sum).isZero();
		assertThat(count).isEqualTo(2);
	}

	@Test
	void unbalancedEntryFailsAtCommit() {
		long bank = newBank("EGP");
		long a = newAccount(bank, "CASH_RESERVE", "EGP");
		long b = newAccount(bank, "EQUITY", "EGP");
		AtomicBoolean insertsSucceeded = new AtomicBoolean(false);

		assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
			long id = newEntry(bank);
			newPosting(id, a, 1000, "EGP");
			newPosting(id, b, -999, "EGP");
			insertsSucceeded.set(true);
		})).satisfies(e -> assertThat(sqlState(e)).isEqualTo(INVALID_ENTRY));

		assertThat(insertsSucceeded).isTrue();
	}

	@Test
	void singlePostingEntryFails() {
		long bank = newBank("EGP");
		long a = newAccount(bank, "CASH_RESERVE", "EGP");

		assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
			long id = newEntry(bank);
			newPosting(id, a, 1000, "EGP");
		})).satisfies(e -> assertThat(sqlState(e)).isEqualTo(INVALID_ENTRY));
	}

	@Test
	void entryWithoutPostingsFails() {
		long bank = newBank("EGP");

		assertThatThrownBy(() -> tx.executeWithoutResult(s -> newEntry(bank)))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(INVALID_ENTRY));
	}

	@Test
	void mixedCurrenciesInOneEntryFail() {
		long bank = newBank("EGP");
		long egp = newAccount(bank, "CASH_RESERVE", "EGP");
		long usd = newAccount(bank, "EQUITY", "USD");

		assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
			long id = newEntry(bank);
			newPosting(id, egp, 1000, "EGP");
			newPosting(id, usd, -1000, "USD");
		})).satisfies(e -> assertThat(sqlState(e)).isEqualTo(INVALID_ENTRY));
	}

	@Test
	void updatingPostingFailsAsAppendOnly() {
		long entry = committedBalancedEntry();

		assertThatThrownBy(() -> jdbc.update("UPDATE posting SET amount_minor = 5 WHERE entry_id = ?", entry))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(APPEND_ONLY));
	}

	@Test
	void deletingJournalEntryFailsAsAppendOnly() {
		long entry = committedBalancedEntry();

		assertThatThrownBy(() -> jdbc.update("DELETE FROM journal_entry WHERE id = ?", entry))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(APPEND_ONLY));
	}

	@Test
	void deletingPostingAndUpdatingJournalEntryFailAsAppendOnly() {
		long entry = committedBalancedEntry();

		assertThatThrownBy(() -> jdbc.update("DELETE FROM posting WHERE entry_id = ?", entry))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(APPEND_ONLY));
		assertThatThrownBy(() -> jdbc.update("UPDATE journal_entry SET created_by = 'x' WHERE id = ?", entry))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(APPEND_ONLY));
	}

	@Test
	void truncatingPostingOrJournalEntryFailsAsAppendOnly() {
		committedBalancedEntry();

		assertThatThrownBy(() -> jdbc.execute("TRUNCATE posting CASCADE"))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(APPEND_ONLY));
		assertThatThrownBy(() -> jdbc.execute("TRUNCATE journal_entry CASCADE"))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(APPEND_ONLY));
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM posting", Long.class)).isPositive();
	}

	// ---------------------------------------------------------------- account_balance

	@Test
	void negativeBalanceRejectedWhenNegativeNotAllowed() {
		long bank = newBank("EGP");
		long acc = newAccount(bank, "CUSTOMER_DEPOSIT", "EGP");

		assertThatThrownBy(() -> jdbc.update(
				"INSERT INTO account_balance (account_id, currency, normal_sign, allow_negative, balance_minor) "
						+ "VALUES (?, 'EGP', -1, false, -1)", acc))
				.satisfies(e -> {
					assertThat(sqlState(e)).isEqualTo(INVALID_ENTRY);
					assertThat(e).hasStackTraceContaining("ck_account_balance_non_negative");
				});
	}

	@Test
	void negativeBalanceAllowedWhenFlagged() {
		long bank = newBank("EGP");
		long acc = newAccount(bank, "EQUITY", "EGP");

		int rows = jdbc.update(
				"INSERT INTO account_balance (account_id, currency, normal_sign, allow_negative, balance_minor) "
						+ "VALUES (?, 'EGP', -1, true, -1)", acc);

		assertThat(rows).isEqualTo(1);
	}

	@Test
	void updatingBalanceBelowZeroFailsWhenNegativeNotAllowed() {
		long bank = newBank("EGP");
		long acc = newAccount(bank, "CUSTOMER_DEPOSIT", "EGP");
		insertBalance(acc, "EGP", -1, false);

		assertThatThrownBy(() -> jdbc.update(
				"UPDATE account_balance SET balance_minor = balance_minor - 1 WHERE account_id = ?", acc))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(INVALID_ENTRY));
	}

	// ---------------------------------------------------------------- composite FK on currency

	@Test
	void postingCurrencyDifferentFromAccountFailsForeignKey() {
		long bank = newBank("EGP");
		long egp = newAccount(bank, "CASH_RESERVE", "EGP");
		long other = newAccount(bank, "EQUITY", "EGP");

		assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
			long id = newEntry(bank);
			newPosting(id, egp, 1000, "USD");
			newPosting(id, other, -1000, "EGP");
		})).satisfies(e -> assertThat(sqlState(e)).isEqualTo(FK_VIOLATION));
	}

	@Test
	void balanceCurrencyDifferentFromAccountFailsForeignKey() {
		long bank = newBank("EGP");
		long acc = newAccount(bank, "CUSTOMER_DEPOSIT", "EGP");

		assertThatThrownBy(() -> insertBalance(acc, "USD", -1, false))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(FK_VIOLATION));
	}

	// ---------------------------------------------------------------- set-based backstops (V14)

	@Test
	void oneUnbalancedEntryInABulkStatementFailsAtCommit() {
		long bank = newBank("EGP");
		long a = newAccount(bank, "CASH_RESERVE", "EGP");
		long b = newAccount(bank, "EQUITY", "EGP");

		assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
			long good = newEntry(bank);
			long bad = newEntry(bank);
			jdbc.update("INSERT INTO posting (entry_id, account_id, amount_minor, currency) VALUES "
					+ "(?, ?, 10, 'EGP'), (?, ?, -10, 'EGP'), (?, ?, 10, 'EGP'), (?, ?, -9, 'EGP')",
					good, a, good, b, bad, a, bad, b);
		})).satisfies(e -> assertThat(sqlState(e)).isEqualTo(INVALID_ENTRY));
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ledger_balance_check", Long.class)).isZero();
	}

	@Test
	void rowsPointingAtMissingParentsFail() {
		long bank = newBank("EGP");
		long a = newAccount(bank, "CASH_RESERVE", "EGP");

		assertThatThrownBy(() -> newPosting(-1, a, 10, "EGP"))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(FK_VIOLATION));
		assertThatThrownBy(() -> tx.executeWithoutResult(s -> newPosting(newEntry(bank), -1, 10, "EGP")))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(FK_VIOLATION));
		assertThatThrownBy(() -> newEntry(-1))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(FK_VIOLATION));
		assertThatThrownBy(() -> newAccount(-1, "EQUITY", "EGP"))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(FK_VIOLATION));
	}

	@Test
	void referencedParentsCannotBeRemovedOrRekeyed() {
		long bank = newBank("EGP");
		long account = newAccount(bank, "CASH_RESERVE", "EGP");
		insertBalance(account, "EGP", 1, false);

		for (String sql : new String[] { "DELETE FROM account WHERE id = " + account,
				"UPDATE account SET currency = 'USD' WHERE id = " + account,
				"DELETE FROM bank WHERE id = " + bank,
				"UPDATE account_balance SET currency = 'USD' WHERE account_id = " + account,
				"TRUNCATE account CASCADE", "TRUNCATE bank CASCADE" }) {
			assertThatThrownBy(() -> jdbc.execute(sql)).as(sql)
					.satisfies(e -> assertThat(sqlState(e)).isIn(FK_VIOLATION, APPEND_ONLY));
		}
	}

	// ---------------------------------------------------------------- idempotency keys

	@Test
	void duplicateJournalEntryIdempotencyKeyFails() {
		long bank = newBank("EGP");
		long a = newAccount(bank, "CASH_RESERVE", "EGP");
		long b = newAccount(bank, "EQUITY", "EGP");
		String key = "dup-" + UUID.randomUUID();
		tx.executeWithoutResult(s -> {
			long id = newEntryWithKey(bank, key);
			newPosting(id, a, 10, "EGP");
			newPosting(id, b, -10, "EGP");
		});
		// The unique violation fires immediately, before any deferred balance check.
		assertThatThrownBy(() -> tx.executeWithoutResult(s -> newEntryWithKey(bank, key)))
				.satisfies(e -> {
					assertThat(sqlState(e)).isEqualTo(UNIQUE_VIOLATION);
					assertThat(e).hasStackTraceContaining("ux_journal_entry_idempotency_key");
				});
	}

	@Test
	void duplicateWithdrawalRequestIdempotencyKeyFails() {
		long bank = newBank("EGP");
		long acc = newAccount(bank, "CUSTOMER_DEPOSIT", "EGP");
		String key = "wd-" + UUID.randomUUID();
		insertRejectedWithdrawal(acc, key);

		assertThatThrownBy(() -> insertRejectedWithdrawal(acc, key))
				.satisfies(e -> {
					assertThat(sqlState(e)).isEqualTo(UNIQUE_VIOLATION);
					assertThat(e).hasStackTraceContaining("ux_withdrawal_request_idempotency_key");
				});
	}

	// ---------------------------------------------------------------- withdrawal_request CHECKs

	@Test
	void settledWithdrawalWithoutJournalEntryFails() {
		long bank = newBank("EGP");
		long acc = newAccount(bank, "CUSTOMER_DEPOSIT", "EGP");

		assertThatThrownBy(() -> jdbc.update(
				"INSERT INTO withdrawal_request (account_id, amount_minor, currency, status, idempotency_key, "
						+ "balance_after_minor, settled_at) VALUES (?, 100, 'EGP', 'SETTLED', ?, 0, now())",
				acc, "wd-" + UUID.randomUUID()))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(INVALID_ENTRY));
	}

	@Test
	void rejectedWithdrawalWithoutReasonFails() {
		long bank = newBank("EGP");
		long acc = newAccount(bank, "CUSTOMER_DEPOSIT", "EGP");

		assertThatThrownBy(() -> jdbc.update(
				"INSERT INTO withdrawal_request (account_id, amount_minor, currency, status, idempotency_key) "
						+ "VALUES (?, 100, 'EGP', 'REJECTED', ?)", acc, "wd-" + UUID.randomUUID()))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(INVALID_ENTRY));
	}

	@Test
	void validSettledAndRejectedWithdrawalsInsert() {
		long bank = newBank("EGP");
		long a = newAccount(bank, "CASH_RESERVE", "EGP");
		long b = newAccount(bank, "CUSTOMER_DEPOSIT", "EGP");
		long entry = tx.execute(s -> {
			long id = newEntry(bank);
			newPosting(id, b, 100, "EGP");
			newPosting(id, a, -100, "EGP");
			return id;
		});

		assertThatCode(() -> {
			jdbc.update("INSERT INTO withdrawal_request (account_id, amount_minor, currency, status, "
					+ "idempotency_key, journal_entry_id, balance_after_minor, settled_at) "
					+ "VALUES (?, 100, 'EGP', 'SETTLED', ?, ?, 0, now())", b, "wd-" + UUID.randomUUID(), entry);
			insertRejectedWithdrawal(b, "wd-" + UUID.randomUUID());
		}).doesNotThrowAnyException();
	}

	// ---------------------------------------------------------------- helpers

	private long newBank(String currency) {
		return jdbc.queryForObject("INSERT INTO bank (name, currency) VALUES (?, ?) RETURNING id", Long.class,
				"bank-" + UUID.randomUUID(), currency);
	}

	private long newAccount(long bankId, String type, String currency) {
		return jdbc.queryForObject(
				"INSERT INTO account (bank_id, type, currency) VALUES (?, ?, ?) RETURNING id", Long.class,
				bankId, type, currency);
	}

	private void insertBalance(long accountId, String currency, int normalSign, boolean allowNegative) {
		jdbc.update("INSERT INTO account_balance (account_id, currency, normal_sign, allow_negative) "
				+ "VALUES (?, ?, ?, ?)", accountId, currency, normalSign, allowNegative);
	}

	private long newEntry(long bankId) {
		return newEntryWithKey(bankId, "je-" + UUID.randomUUID());
	}

	private long newEntryWithKey(long bankId, String key) {
		return jdbc.queryForObject(
				"INSERT INTO journal_entry (bank_id, kind, idempotency_key, created_by) "
						+ "VALUES (?, 'DEPOSIT', ?, 'test') RETURNING id", Long.class, bankId, key);
	}

	private void newPosting(long entryId, long accountId, long amountMinor, String currency) {
		jdbc.update("INSERT INTO posting (entry_id, account_id, amount_minor, currency) VALUES (?, ?, ?, ?)",
				entryId, accountId, amountMinor, currency);
	}

	private void insertRejectedWithdrawal(long accountId, String key) {
		jdbc.update("INSERT INTO withdrawal_request (account_id, amount_minor, currency, status, reject_reason, "
				+ "idempotency_key) VALUES (?, 100, 'EGP', 'REJECTED', 'INSUFFICIENT_FUNDS', ?)", accountId, key);
	}

	private long committedBalancedEntry() {
		long bank = newBank("EGP");
		long a = newAccount(bank, "CASH_RESERVE", "EGP");
		long b = newAccount(bank, "EQUITY", "EGP");
		return tx.execute(s -> {
			long id = newEntry(bank);
			newPosting(id, a, 500, "EGP");
			newPosting(id, b, -500, "EGP");
			return id;
		});
	}

	/** Walks the cause chain to the first {@link SQLException} and returns its SQLState. */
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
