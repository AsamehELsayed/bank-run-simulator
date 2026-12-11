package com.bankrun.simulation.internal.persistence;

import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Rows of {@code customer_generation} and the customers they created; both append-only. */
@Repository
public class CustomerGenerationRepository {

    public record Row(long id, long bankId, String requestSha256, long seed, int customerCount,
                      long totalDepositsMinor, String currency, int retailCount, int smeCount, int corporateCount) {}

    private final JdbcClient jdbc;
    private final JdbcTemplate template;

    CustomerGenerationRepository(JdbcClient jdbc, JdbcTemplate template) {
        this.jdbc = jdbc;
        this.template = template;
    }

    public Optional<Row> findByKey(String idempotencyKey) {
        return jdbc.sql("SELECT id, bank_id, request_sha256, seed, customer_count, total_deposits_minor, currency, "
                        + "retail_count, sme_count, corporate_count FROM customer_generation "
                        + "WHERE idempotency_key = ?")
                .param(idempotencyKey).query(Row.class).optional();
    }

    public long insert(long bankId, String idempotencyKey, String requestSha256, long seed, int count, long total,
                       String currency, int retail, int sme, int corporate) {
        return jdbc.sql("INSERT INTO customer_generation (bank_id, idempotency_key, request_sha256, seed, "
                        + "customer_count, total_deposits_minor, currency, retail_count, sme_count, corporate_count) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id")
                .params(bankId, idempotencyKey, requestSha256, seed, count, total, currency, retail, sme, corporate)
                .query(Long.class).single();
    }

    public void insertCustomers(long bankId, long generationId, Long[] accountIds, String[] segments,
                                Long[] opening, Integer[] degrees) {
        template.update("INSERT INTO sim_customer (bank_id, account_id, generation_id, ordinal, segment, "
                        + "opening_balance_minor, network_degree) "
                        + "SELECT ?, c.account_id, ?, c.n - 1, c.segment, c.opening, c.degree "
                        + "FROM unnest(CAST(? AS bigint[]), CAST(? AS text[]), CAST(? AS bigint[]), CAST(? AS int[])) "
                        + "WITH ORDINALITY AS c(account_id, segment, opening, degree, n)",
                ps -> {
                    ps.setLong(1, bankId);
                    ps.setLong(2, generationId);
                    ps.setObject(3, accountIds);
                    ps.setObject(4, segments);
                    ps.setObject(5, opening);
                    ps.setObject(6, degrees);
                });
    }
}
