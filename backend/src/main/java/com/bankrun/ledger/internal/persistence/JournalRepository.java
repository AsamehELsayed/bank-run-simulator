package com.bankrun.ledger.internal.persistence;

import java.util.Arrays;
import com.bankrun.ledger.EntryKind;
import java.time.Instant;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** JdbcClient access to the append-only {@code journal_entry} and {@code posting} tables. */
@Repository
public class JournalRepository {

    /** Generated id and database timestamp of a new entry. */
    public record InsertedEntry(long id, Instant occurredAt) {}

    private final JdbcClient jdbc;

    JournalRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @throws DuplicateKeyException when the idempotency key already exists (ux_journal_entry_idempotency_key).
     *     The surrounding PostgreSQL transaction is aborted by this error and must roll back.
     */
    public InsertedEntry insertEntry(long bankId, EntryKind kind, String idempotencyKey, String createdBy,
                                     Long simRunId, Long simTime) {
        return jdbc.sql("""
                        INSERT INTO journal_entry (bank_id, sim_run_id, kind, idempotency_key, sim_time, created_by,
                                               occurred_at)
                        VALUES (:bankId, :simRunId, :kind, :key, :simTime, :createdBy, clock_timestamp())
                        RETURNING id, occurred_at""")
                .param("bankId", bankId)
                .param("simRunId", simRunId)
                .param("kind", kind.name())
                .param("key", idempotencyKey)
                .param("simTime", simTime)
                .param("createdBy", createdBy)
                .query((rs, i) -> new InsertedEntry(rs.getLong("id"), rs.getTimestamp("occurred_at").toInstant()))
                .single();
    }

    public void insertPosting(long entryId, long accountId, long amountMinor, String currency) {
        jdbc.sql("""
                        INSERT INTO posting (entry_id, account_id, amount_minor, currency)
                        VALUES (:entryId, :accountId, :amount, :currency)""")
                .param("entryId", entryId)
                .param("accountId", accountId)
                .param("amount", amountMinor)
                .param("currency", currency)
                .update();
    }

    /** Check (a): entries of the bank whose postings do not sum to 0. */
    public List<Long> findUnbalancedEntryIds(long bankId) {
        return jdbc.sql("""
                        SELECT je.id
                          FROM journal_entry je
                          LEFT JOIN posting p ON p.entry_id = je.id
                         WHERE je.bank_id = :bankId
                         GROUP BY je.id
                        HAVING COALESCE(SUM(p.amount_minor), 0) <> 0
                         ORDER BY je.id""")
                .param("bankId", bankId)
                .query(Long.class)
                .list();
    }

    /** Check (b): SUM of all postings on the bank's accounts (must be 0). */
    public long trialBalance(long bankId) {
        return jdbc.sql("""
                        SELECT COALESCE(SUM(p.amount_minor), 0)
                          FROM posting p JOIN account a ON a.id = p.account_id
                         WHERE a.bank_id = :bankId""")
                .param("bankId", bankId)
                .query(Long.class)
                .single();
    }

    /** Check (c): accounts whose projection differs from normal_sign * SUM(postings), or lack a balance row. */
    public List<Long> findDriftedAccountIds(long bankId) {
        return jdbc.sql("""
                        SELECT a.id
                          FROM account a
                          LEFT JOIN account_balance ab ON ab.account_id = a.id
                          LEFT JOIN LATERAL (SELECT COALESCE(SUM(amount_minor), 0) AS s
                                               FROM posting WHERE account_id = a.id) p ON true
                         WHERE a.bank_id = :bankId
                           AND (ab.account_id IS NULL OR ab.balance_minor::numeric <> ab.normal_sign * p.s)
                         ORDER BY a.id""")
                .param("bankId", bankId)
                .query(Long.class)
                .list();
    }

    /** Pre-allocates {@code n} entry ids from the identity sequence, ascending (RETURNING order is not guaranteed). */
    public long[] nextEntryIds(int n) {
        // the scalar sub-select resolves the sequence once, not once per row
        long[] ids = jdbc.sql("SELECT nextval((SELECT pg_get_serial_sequence('journal_entry', 'id')::regclass)) "
                        + "FROM generate_series(1, :n)")
                .param("n", n)
                .query(Long.class)
                .list().stream().mapToLong(Long::longValue).toArray();
        Arrays.sort(ids);
        return ids;
    }

    /**
     * One entry per (id, key) pair, all with the same header; {@code occurred_at} keeps its DB default.
     *
     * @throws DuplicateKeyException when any idempotency key already exists; the transaction must roll back.
     */
    public void insertEntries(long[] ids, long bankId, Long simRunId, EntryKind kind, String[] idempotencyKeys,
                              Long simTime, String createdBy) {
        jdbc.sql("""
                        INSERT INTO journal_entry (id, bank_id, sim_run_id, kind, idempotency_key, sim_time, created_by)
                        OVERRIDING SYSTEM VALUE
                        SELECT t.id, CAST(:bankId AS bigint), CAST(:simRunId AS bigint), CAST(:kind AS text), t.key,
                               CAST(:simTime AS bigint), CAST(:createdBy AS text)
                          FROM unnest(CAST(:ids AS bigint[]), CAST(:keys AS text[])) AS t(id, key)""")
                .param("bankId", bankId)
                .param("simRunId", simRunId)
                .param("kind", kind.name())
                .param("simTime", simTime)
                .param("createdBy", createdBy)
                .param("ids", Arrays.stream(ids).boxed().toArray(Long[]::new))
                .param("keys", idempotencyKeys)
                .update();
    }

    /** One posting per array position, all in one currency. */
    public void insertPostings(long[] entryIds, long[] accountIds, long[] amountsMinor, String currency) {
        jdbc.sql("""
                        INSERT INTO posting (entry_id, account_id, amount_minor, currency)
                        SELECT t.entry_id, t.account_id, t.amount, CAST(:currency AS text)
                          FROM unnest(CAST(:entryIds AS bigint[]), CAST(:accountIds AS bigint[]),
                                      CAST(:amounts AS bigint[])) AS t(entry_id, account_id, amount)""")
                .param("currency", currency)
                .param("entryIds", Arrays.stream(entryIds).boxed().toArray(Long[]::new))
                .param("accountIds", Arrays.stream(accountIds).boxed().toArray(Long[]::new))
                .param("amounts", Arrays.stream(amountsMinor).boxed().toArray(Long[]::new))
                .update();
    }
}
