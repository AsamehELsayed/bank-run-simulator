package com.bankrun.ledger.internal.persistence;

import com.bankrun.ledger.AccountType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** JdbcClient access to {@code account} (immutable rows; never locked). */
@Repository
public class AccountRepository {

    private static final String COLUMNS = "id, bank_id, type, currency, customer_id";

    private final JdbcClient jdbc;

    AccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long insert(long bankId, AccountType type, Long customerId, String currency) {
        return jdbc.sql("""
                        INSERT INTO account (bank_id, type, customer_id, currency)
                        VALUES (:bankId, :type, :customerId, :currency) RETURNING id""")
                .param("bankId", bankId)
                .param("type", type.name())
                .param("customerId", customerId)
                .param("currency", currency)
                .query(Long.class)
                .single();
    }

    public Optional<AccountRow> find(long accountId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM account WHERE id = :id")
                .param("id", accountId)
                .query((rs, i) -> map(rs))
                .optional();
    }

    public Optional<Long> findIdByBankAndType(long bankId, AccountType type) {
        return jdbc.sql("SELECT id FROM account WHERE bank_id = :bankId AND type = :type ORDER BY id LIMIT 1")
                .param("bankId", bankId)
                .param("type", type.name())
                .query(Long.class)
                .optional();
    }

    /** Ids among {@code ids} that do not belong to {@code bankId}, ascending. */
    public List<Long> findIdsOutsideBank(Collection<Long> ids, long bankId) {
        return jdbc.sql("SELECT id FROM account WHERE id IN (:ids) AND bank_id <> :bankId ORDER BY id")
                .param("ids", ids)
                .param("bankId", bankId)
                .query(Long.class)
                .list();
    }

    private static AccountRow map(java.sql.ResultSet rs) throws java.sql.SQLException {
        long customer = rs.getLong("customer_id");
        Long customerId = rs.wasNull() ? null : customer;
        return new AccountRow(rs.getLong("id"), rs.getLong("bank_id"), AccountType.valueOf(rs.getString("type")),
                rs.getString("currency"), customerId);
    }
}
