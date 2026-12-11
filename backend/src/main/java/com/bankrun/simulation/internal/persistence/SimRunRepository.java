package com.bankrun.simulation.internal.persistence;

import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Rows of {@code sim_run}; status transitions are also guarded by a database trigger. */
@Repository
public class SimRunRepository {

    private static final String COLUMNS = "id, scenario_id, idempotency_key, request_sha256, seed, customer_count, "
            + "duration_sim_seconds, tick_sim_seconds, params::text AS params, params_sha256, status, bank_id, "
            + "sim_time, snapshot_count, outcome, failure_reason, failed_at_sim_time, result_sha256, error_code";

    private final JdbcClient jdbc;

    SimRunRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long insertQueued(long scenarioId, String idempotencyKey, String requestSha256, long seed,
                             int customers, long durationSimSeconds, int tickSimSeconds, String params,
                             String paramsSha256) {
        return jdbc.sql("INSERT INTO sim_run (scenario_id, idempotency_key, request_sha256, seed, customer_count, "
                        + "duration_sim_seconds, tick_sim_seconds, params, params_sha256) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?) RETURNING id")
                .params(scenarioId, idempotencyKey, requestSha256, seed, customers, durationSimSeconds,
                        tickSimSeconds, params, paramsSha256)
                .query(Long.class)
                .single();
    }

    public Optional<SimRunRow> find(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM sim_run WHERE id = ?").param(id).query(SimRunRow.class)
                .optional();
    }

    public Optional<SimRunRow> findByKey(String idempotencyKey) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM sim_run WHERE idempotency_key = ?").param(idempotencyKey)
                .query(SimRunRow.class).optional();
    }

    public int countPending() {
        return jdbc.sql("SELECT count(*) FROM sim_run WHERE status IN ('QUEUED','RUNNING')").query(Integer.class)
                .single();
    }

    public boolean markRunning(long id) {
        return jdbc.sql("UPDATE sim_run SET status = 'RUNNING', started_at = now() "
                + "WHERE id = ? AND status = 'QUEUED'").param(id).update() == 1;
    }

    public void setBank(long id, long bankId) {
        jdbc.sql("UPDATE sim_run SET bank_id = ? WHERE id = ?").params(bankId, id).update();
    }

    public void progress(long id, long simTime, int snapshotCount) {
        jdbc.sql("UPDATE sim_run SET sim_time = ?, snapshot_count = ? WHERE id = ?")
                .params(simTime, snapshotCount, id).update();
    }

    public void complete(long id, String outcome, String failureReason, Long failedAtSimTime, String resultSha256) {
        jdbc.sql("UPDATE sim_run SET status = 'COMPLETED', outcome = ?, failure_reason = ?, "
                        + "failed_at_sim_time = ?, result_sha256 = ?, finished_at = now() WHERE id = ?")
                .params(outcome, failureReason, failedAtSimTime, resultSha256, id)
                .update();
    }

    public void markError(long id) {
        jdbc.sql("UPDATE sim_run SET status = 'ERROR', error_code = 'ENGINE_ERROR', finished_at = now() "
                + "WHERE id = ? AND status IN ('QUEUED','RUNNING')").param(id).update();
    }

    public int abortPending() {
        return jdbc.sql("UPDATE sim_run SET status = 'ABORTED', error_code = 'RESTART', finished_at = now() "
                + "WHERE status IN ('QUEUED','RUNNING')").update();
    }
}
