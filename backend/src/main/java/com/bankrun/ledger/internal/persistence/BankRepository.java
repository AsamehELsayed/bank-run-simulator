package com.bankrun.ledger.internal.persistence;

import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** JdbcClient access to {@code bank}. */
@Repository
public class BankRepository {

    private final JdbcClient jdbc;

    BankRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long insert(String name, String currency) {
        return jdbc.sql("INSERT INTO bank (name, currency) VALUES (:name, :currency) RETURNING id")
                .param("name", name)
                .param("currency", currency)
                .query(Long.class)
                .single();
    }

    public Optional<String> findCurrency(long bankId) {
        return jdbc.sql("SELECT currency FROM bank WHERE id = :id")
                .param("id", bankId)
                .query(String.class)
                .optional();
    }
}
