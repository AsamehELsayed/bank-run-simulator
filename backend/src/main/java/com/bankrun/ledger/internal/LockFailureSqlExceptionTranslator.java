package com.bankrun.ledger.internal;

import java.sql.SQLException;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.CannotSerializeTransactionException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.jdbc.support.SQLExceptionTranslator;

/**
 * Makes PostgreSQL lock failures surface as {@link org.springframework.dao.PessimisticLockingFailureException}
 * subtypes regardless of how Spring's default translator classifies them: 55P03 (lock_timeout) becomes
 * {@link CannotAcquireLockException}, 40P01 (deadlock) {@link DeadlockLoserDataAccessException}, 40001
 * {@link CannotSerializeTransactionException}. Everything else goes to the delegate.
 */
final class LockFailureSqlExceptionTranslator implements SQLExceptionTranslator {

    static final String LOCK_NOT_AVAILABLE = "55P03";
    static final String DEADLOCK_DETECTED = "40P01";
    static final String SERIALIZATION_FAILURE = "40001";

    private final SQLExceptionTranslator delegate;

    LockFailureSqlExceptionTranslator(SQLExceptionTranslator delegate) {
        this.delegate = delegate;
    }

    @Override
    public DataAccessException translate(String task, String sql, SQLException ex) {
        String message = task + "; SQL [" + sql + "]; " + ex.getMessage();
        for (SQLException e = ex; e != null; e = e.getNextException()) {
            String state = e.getSQLState();
            if (LOCK_NOT_AVAILABLE.equals(state)) {
                return new CannotAcquireLockException(message, ex);
            }
            if (DEADLOCK_DETECTED.equals(state)) {
                return new DeadlockLoserDataAccessException(message, ex);
            }
            if (SERIALIZATION_FAILURE.equals(state)) {
                return new CannotSerializeTransactionException(message, ex);
            }
        }
        return delegate.translate(task, sql, ex);
    }
}
