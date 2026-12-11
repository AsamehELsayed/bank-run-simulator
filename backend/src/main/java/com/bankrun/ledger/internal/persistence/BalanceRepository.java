package com.bankrun.ledger.internal.persistence;

import java.util.Arrays;
import com.bankrun.ledger.AccountType;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * JdbcClient access to {@code account_balance}, the only mutable ledger table.
 * Callers must already be inside a transaction when using {@link #lockForUpdate} and {@link #applyDelta}.
 */
@Repository
public class BalanceRepository {

    private static final String COLUMNS = "account_id, currency, normal_sign, allow_negative, balance_minor";

    private final JdbcClient jdbc;

    private final Timer lockWait;

    BalanceRepository(JdbcClient jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.lockWait = Timer.builder("bankrun.ledger.lock.wait")
                .description("Duration of the SELECT ... FOR UPDATE on balance rows").register(meters);
    }

    /** Balance and optimistic version of one row, read without a lock. */
    public record Versioned(long balanceMinor, long version) {}

    public Optional<Versioned> findVersioned(long accountId) {
        return jdbc.sql("SELECT balance_minor, version FROM account_balance WHERE account_id = :id")
                .param("id", accountId)
                .query((rs, i) -> new Versioned(rs.getLong(1), rs.getLong(2)))
                .optional();
    }

    /**
     * Takes the row lock without waiting: fails at once (55P03) when another transaction holds it. A caller that
     * already holds a higher-id row can therefore never close a deadlock cycle through this one.
     */
    public void lockNoWait(long accountId) {
        jdbc.sql("SELECT account_id FROM account_balance WHERE account_id = :id FOR UPDATE NOWAIT")
                .param("id", accountId)
                .query(Long.class)
                .single();
    }

    /**
     * Compare-and-set on the version: false when another transaction changed the row since it was read. Under READ
     * COMMITTED this waits for an uncommitted writer and then re-checks the version, so no update is ever lost.
     */
    public boolean applyDeltaIfVersion(long accountId, long delta, long expectedVersion) {
        return jdbc.sql("""
                        UPDATE account_balance
                           SET balance_minor = balance_minor + :delta, version = version + 1, updated_at = now()
                         WHERE account_id = :id AND version = :version""")
                .param("delta", delta)
                .param("id", accountId)
                .param("version", expectedVersion)
                .update() == 1;
    }

    public void insert(long accountId, String currency, int normalSign, boolean allowNegative) {
        jdbc.sql("""
                        INSERT INTO account_balance (account_id, currency, normal_sign, allow_negative)
                        VALUES (:id, :currency, :sign, :allowNegative)""")
                .param("id", accountId)
                .param("currency", currency)
                .param("sign", normalSign)
                .param("allowNegative", allowNegative)
                .update();
    }

    /**
     * One statement, rows locked in ascending account id (the LockRows node sits above the Sort).
     * Returns only the rows that exist; the caller checks for missing ids.
     */
    public List<BalanceRow> lockForUpdate(Collection<Long> sortedIds) {
        return lockWait.record(() -> jdbc.sql("SELECT " + COLUMNS
                        + " FROM account_balance WHERE account_id IN (:ids) ORDER BY account_id FOR UPDATE")
                .param("ids", sortedIds)
                .query((rs, i) -> map(rs))
                .list());
    }

    public Optional<BalanceRow> find(long accountId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM account_balance WHERE account_id = :id")
                .param("id", accountId)
                .query((rs, i) -> map(rs))
                .optional();
    }

    /** Atomic projection update; returns the new natural balance. Requires the row lock. */
    public long applyDelta(long accountId, long delta) {
        return jdbc.sql("""
                        UPDATE account_balance
                           SET balance_minor = balance_minor + :delta, version = version + 1, updated_at = now()
                         WHERE account_id = :id
                        RETURNING balance_minor""")
                .param("delta", delta)
                .param("id", accountId)
                .query(Long.class)
                .single();
    }

    /** Sum of natural balances per account type for a bank (types without accounts are absent). */
    public Map<AccountType, Long> sumByType(long bankId) {
        Map<AccountType, Long> result = new EnumMap<>(AccountType.class);
        jdbc.sql("""
                        SELECT a.type AS type, COALESCE(SUM(ab.balance_minor), 0) AS total
                          FROM account a JOIN account_balance ab ON ab.account_id = a.id
                         WHERE a.bank_id = :bank
                         GROUP BY a.type""")
                .param("bank", bankId)
                .query((rs, i) -> {
                    result.put(AccountType.valueOf(rs.getString("type")), rs.getLong("total"));
                    return null;
                })
                .list();
        return result;
    }

    /** Insured/uninsured split over CUSTOMER_DEPOSIT accounts of a bank. */
    public DepositTotals depositTotals(long bankId, long cap) {
        return jdbc.sql("""
                        SELECT COALESCE(SUM(LEAST(ab.balance_minor, :cap)), 0)        AS insured,
                               COALESCE(SUM(GREATEST(ab.balance_minor - :cap, 0)), 0) AS uninsured,
                               COALESCE(SUM(ab.balance_minor), 0)                     AS total,
                               COUNT(*)                                               AS accounts
                          FROM account a JOIN account_balance ab ON ab.account_id = a.id
                         WHERE a.bank_id = :bank AND a.type = 'CUSTOMER_DEPOSIT'""")
                .param("bank", bankId)
                .param("cap", cap)
                .query((rs, i) -> new DepositTotals(rs.getLong("insured"), rs.getLong("uninsured"),
                        rs.getLong("total"), rs.getLong("accounts")))
                .single();
    }

    public record DepositTotals(long insured, long uninsured, long total, long accounts) {}

    /**
     * Per account type of a bank: natural balance sum, and the insured/uninsured split under {@code cap} (computed
     * for CUSTOMER_DEPOSIT only, 0 for other types: EQUITY may be negative, and balance - cap would overflow bigint).
     * One scan instead of {@link #sumByType} plus {@link #depositTotals}.
     */
    public Map<AccountType, DepositTotals> totalsByType(long bankId, long cap) {
        Map<AccountType, DepositTotals> result = new EnumMap<>(AccountType.class);
        jdbc.sql("""
                        SELECT a.type                                                 AS type,
                               COALESCE(SUM(LEAST(ab.balance_minor, :cap))
                                        FILTER (WHERE a.type = 'CUSTOMER_DEPOSIT'), 0) AS insured,
                               COALESCE(SUM(GREATEST(ab.balance_minor - :cap, 0))
                                        FILTER (WHERE a.type = 'CUSTOMER_DEPOSIT'), 0) AS uninsured,
                               COALESCE(SUM(ab.balance_minor), 0)                     AS total,
                               COUNT(*)                                               AS accounts
                          FROM account a JOIN account_balance ab ON ab.account_id = a.id
                         WHERE a.bank_id = :bank
                         GROUP BY a.type""")
                .param("bank", bankId)
                .param("cap", cap)
                .query((rs, i) -> {
                    result.put(AccountType.valueOf(rs.getString("type")), new DepositTotals(rs.getLong("insured"),
                            rs.getLong("uninsured"), rs.getLong("total"), rs.getLong("accounts")));
                    return null;
                })
                .list();
        return result;
    }

    /** ANALYZE of the tables a bulk load fills; ledger_balance_check is always near empty. */
    public void analyzeLedgerTables() {
        jdbc.sql("ANALYZE account, account_balance, journal_entry, posting").update();
    }

    private static BalanceRow map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new BalanceRow(rs.getLong("account_id"), rs.getString("currency"), rs.getInt("normal_sign"),
                rs.getBoolean("allow_negative"), rs.getLong("balance_minor"));
    }

    // Set-based statements of the batch API (M3 plan D2). Each binds one array parameter per column.

    /** A new natural balance returned by {@link #applyDeltas}. */
    public record UpdatedBalance(long accountId, long balanceMinor) {}

    /** Like {@link #lockForUpdate}, with the ids bound as one array so any number of them fits. */
    public List<BalanceRow> lockForUpdateAny(long[] sortedIds) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM account_balance"
                        + " WHERE account_id = ANY(CAST(:ids AS bigint[])) ORDER BY account_id FOR UPDATE")
                .param("ids", boxed(sortedIds))
                .query((rs, i) -> map(rs))
                .list();
    }

    /** Ids must be distinct (a duplicate would be applied once). Requires the row locks. */
    public List<UpdatedBalance> applyDeltas(long[] accountIds, long[] deltas) {
        return jdbc.sql("""
                        UPDATE account_balance ab
                           SET balance_minor = ab.balance_minor + d.delta, version = ab.version + 1, updated_at = now()
                          FROM unnest(CAST(:ids AS bigint[]), CAST(:deltas AS bigint[])) AS d(id, delta)
                         WHERE ab.account_id = d.id
                        RETURNING ab.account_id, ab.balance_minor""")
                .param("ids", boxed(accountIds))
                .param("deltas", boxed(deltas))
                .query((rs, i) -> new UpdatedBalance(rs.getLong(1), rs.getLong(2)))
                .list();
    }

    public void insertBalances(long[] accountIds, String currency, int normalSign, boolean allowNegative,
                               long[] balancesMinor) {
        jdbc.sql("""
                        INSERT INTO account_balance (account_id, currency, normal_sign, allow_negative, balance_minor)
                        SELECT t.id, CAST(:currency AS text), CAST(:sign AS smallint), CAST(:allowNegative AS boolean),
                               t.balance
                          FROM unnest(CAST(:ids AS bigint[]), CAST(:balances AS bigint[])) AS t(id, balance)""")
                .param("currency", currency)
                .param("sign", normalSign)
                .param("allowNegative", allowNegative)
                .param("ids", boxed(accountIds))
                .param("balances", boxed(balancesMinor))
                .update();
    }

    /** Natural balances in input order; null where the account has no balance row. */
    public List<Long> balancesOf(long[] accountIds) {
        return jdbc.sql("""
                        SELECT ab.balance_minor
                          FROM unnest(CAST(:ids AS bigint[])) WITH ORDINALITY AS t(id, ord)
                          LEFT JOIN account_balance ab ON ab.account_id = t.id
                         ORDER BY t.ord""")
                .param("ids", boxed(accountIds))
                .query((rs, i) -> {
                    long balance = rs.getLong(1);
                    return rs.wasNull() ? null : balance;
                })
                .list();
    }

    private static Long[] boxed(long[] values) {
        return Arrays.stream(values).boxed().toArray(Long[]::new);
    }
}
