package com.bankrun.ledger.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.UncategorizedSQLException;

/** Pure unit test (no Spring context); lives in the internal package because the translator is package-private. */
class LockFailureSqlExceptionTranslatorTests {

	private final LockFailureSqlExceptionTranslator translator = new LockFailureSqlExceptionTranslator(
			(task, sql, ex) -> new UncategorizedSQLException(task, sql, ex));

	@Test
	void lockTimeoutBecomesCannotAcquireLock() {
		var result = translator.translate("task", "SELECT 1", new SQLException("lock timeout", "55P03"));
		assertThat(result).isInstanceOf(CannotAcquireLockException.class)
			.isInstanceOf(PessimisticLockingFailureException.class);
	}

	@Test
	void deadlockBecomesDeadlockLoser() {
		var result = translator.translate("task", "UPDATE x", new SQLException("deadlock detected", "40P01"));
		assertThat(result).isInstanceOf(DeadlockLoserDataAccessException.class)
			.isInstanceOf(PessimisticLockingFailureException.class);
	}

	@Test
	void stateOnChainedExceptionIsFound() {
		SQLException outer = new SQLException("outer", "XX000");
		outer.setNextException(new SQLException("inner", "40P01"));
		assertThat(translator.translate("task", "UPDATE x", outer)).isInstanceOf(PessimisticLockingFailureException.class);
	}

	@Test
	void otherStatesGoToDelegate() {
		var result = translator.translate("task", "SELECT 1", new SQLException("boom", "XX000"));
		assertThat(result).isInstanceOf(UncategorizedSQLException.class);
	}
}
