package com.bankrun.ledger.internal.persistence;

import com.bankrun.ledger.RejectReason;
import com.bankrun.ledger.WithdrawalStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** JdbcClient access to {@code withdrawal_request}. Timestamps always come from the database. */
@Repository
public class WithdrawalRequestRepository {

    private static final String COLUMNS = "id, account_id, amount_minor, currency, status, reject_reason, "
            + "idempotency_key, journal_entry_id, balance_after_minor, requested_at, settled_at";

    private final JdbcClient jdbc;

    WithdrawalRequestRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<WithdrawalRequestRow> findByKey(String idempotencyKey) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM withdrawal_request WHERE idempotency_key = :key")
                .param("key", idempotencyKey)
                .query((rs, i) -> map(rs))
                .optional();
    }

    /**
     * Inserts a SETTLED row; requested_at is the DB transaction start (now()), settled_at the wall-clock time of the insert.
     *
     * @throws DuplicateKeyException if the idempotency key exists (aborts the surrounding transaction)
     */
    public WithdrawalRequestRow insertSettled(long accountId, long amountMinor, String currency,
                                              String idempotencyKey, long journalEntryId, long balanceAfterMinor) {
        return jdbc.sql("""
                        INSERT INTO withdrawal_request (account_id, amount_minor, currency, status, idempotency_key,
                                                        journal_entry_id, balance_after_minor, settled_at)
                        VALUES (:accountId, :amount, :currency, 'SETTLED', :key, :entryId, :balanceAfter, clock_timestamp())
                        RETURNING\s""" + COLUMNS)
                .param("accountId", accountId)
                .param("amount", amountMinor)
                .param("currency", currency)
                .param("key", idempotencyKey)
                .param("entryId", journalEntryId)
                .param("balanceAfter", balanceAfterMinor)
                .query((rs, i) -> map(rs))
                .single();
    }

    /** @throws DuplicateKeyException if the idempotency key exists (aborts the surrounding transaction) */
    public WithdrawalRequestRow insertRejected(long accountId, long amountMinor, String currency,
                                               String idempotencyKey, RejectReason reason) {
        return jdbc.sql("""
                        INSERT INTO withdrawal_request (account_id, amount_minor, currency, status, reject_reason,
                                                        idempotency_key)
                        VALUES (:accountId, :amount, :currency, 'REJECTED', :reason, :key)
                        RETURNING\s""" + COLUMNS)
                .param("accountId", accountId)
                .param("amount", amountMinor)
                .param("currency", currency)
                .param("reason", reason.name())
                .param("key", idempotencyKey)
                .query((rs, i) -> map(rs))
                .single();
    }

    private static WithdrawalRequestRow map(ResultSet rs) throws SQLException {
        String reason = rs.getString("reject_reason");
        long entry = rs.getLong("journal_entry_id");
        Long entryId = rs.wasNull() ? null : entry;
        long balance = rs.getLong("balance_after_minor");
        Long balanceAfter = rs.wasNull() ? null : balance;
        return new WithdrawalRequestRow(rs.getLong("id"), rs.getLong("account_id"), rs.getLong("amount_minor"),
                rs.getString("currency").strip(), WithdrawalStatus.valueOf(rs.getString("status")),
                reason == null ? null : RejectReason.valueOf(reason), rs.getString("idempotency_key"), entryId,
                balanceAfter, instant(rs.getTimestamp("requested_at")), instant(rs.getTimestamp("settled_at")));
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
