package com.bankrun.simulation.internal.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SimCustomerRepository {

    private final JdbcTemplate jdbc;

    SimCustomerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** One statement for all customers of a run; the array position is the customer ordinal. */
    public void insertRunCustomers(long bankId, long runId, Long[] accountIds, String[] segments, Long[] opening,
                                   Integer[] degrees) {
        int inserted = jdbc.update("INSERT INTO sim_customer (bank_id, account_id, sim_run_id, ordinal, segment, "
                        + "opening_balance_minor, network_degree) "
                        + "SELECT ?, c.account_id, ?, c.n - 1, c.segment, c.opening, c.degree "
                        + "FROM unnest(CAST(? AS bigint[]), CAST(? AS text[]), CAST(? AS bigint[]), CAST(? AS int[])) "
                        + "WITH ORDINALITY AS c(account_id, segment, opening, degree, n)",
                ps -> {
                    ps.setLong(1, bankId);
                    ps.setLong(2, runId);
                    ps.setObject(3, accountIds);
                    ps.setObject(4, segments);
                    ps.setObject(5, opening);
                    ps.setObject(6, degrees);
                });
        if (inserted != accountIds.length) {
            throw new IllegalStateException("inserted " + inserted + " of " + accountIds.length + " customers");
        }
    }
}
