package com.bankrun.ledger.internal.persistence;

import java.util.Arrays;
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

    /** Pre-allocates {@code n} account ids from the identity sequence, ascending. */
    public long[] nextAccountIds(int n) {
        long[] ids = jdbc.sql("SELECT nextval(pg_get_serial_sequence('account', 'id')) FROM generate_series(1, :n)")
                .param("n", n)
                .query(Long.class)
                .list().stream().mapToLong(Long::longValue).toArray();
        Arrays.sort(ids);
        return ids;
    }

    /** CUSTOMER_DEPOSIT accounts without a customer id, one per pre-allocated id. */
    public void insertDepositAccounts(long[] ids, long bankId, String currency) {
        jdbc.sql("""
                        INSERT INTO account (id, bank_id, type, currency)
                        OVERRIDING SYSTEM VALUE
                        SELECT t.id, CAST(:bankId AS bigint), CAST(:type AS text), CAST(:currency AS text)
                          FROM unnest(CAST(:ids AS bigint[])) AS t(id)""")
                .param("bankId", bankId)
                .param("type", AccountType.CUSTOMER_DEPOSIT.name())
                .param("currency", currency)
                .param("ids", Arrays.stream(ids).boxed().toArray(Long[]::new))
                .update();
    }

    /** How many of {@code ids} are CUSTOMER_DEPOSIT accounts of this bank in this currency. */
    public long countCustomerAccounts(long[] ids, long bankId, String currency) {
        return jdbc.sql("""
                        SELECT COUNT(*) FROM account
                         WHERE id = ANY(CAST(:ids AS bigint[])) AND bank_id = :bankId
                           AND type = :type AND currency = :currency""")
                .param("ids", Arrays.stream(ids).boxed().toArray(Long[]::new))
                .param("bankId", bankId)
                .param("type", AccountType.CUSTOMER_DEPOSIT.name())
                .param("currency", currency)
                .query(Long.class)
                .single();
    }
}
