package com.bankrun.ledger.internal.persistence;

import com.bankrun.ledger.AccountType;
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

    BalanceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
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
        return jdbc.sql("SELECT " + COLUMNS
                        + " FROM account_balance WHERE account_id IN (:ids) ORDER BY account_id FOR UPDATE")
                .param("ids", sortedIds)
                .query((rs, i) -> map(rs))
                .list();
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

    private static BalanceRow map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new BalanceRow(rs.getLong("account_id"), rs.getString("currency"), rs.getInt("normal_sign"),
                rs.getBoolean("allow_negative"), rs.getLong("balance_minor"));
    }
}
