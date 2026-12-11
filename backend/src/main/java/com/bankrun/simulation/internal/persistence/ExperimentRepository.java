package com.bankrun.simulation.internal.persistence;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Rows of {@code experiment} and {@code experiment_run}. */
@Repository
public class ExperimentRepository {

    public record Row(long id, long scenarioId, String requestSha256, String spec, int totalRuns, String status) {}

    /** Totals of one grid cell; the money sums are in the scenario's currency. */
    public record CellTotals(long capMinor, BigDecimal contagionPerHour, int completed, int survived,
                             BigDecimal uninsuredMinor, BigDecimal depositsMinor) {}

    private static final String SELECT = "SELECT id, scenario_id, request_sha256, spec::text AS spec, total_runs, "
            + "status FROM experiment ";

    private final JdbcClient jdbc;

    ExperimentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long insert(long scenarioId, String idempotencyKey, String requestSha256, String spec, int totalRuns) {
        return jdbc.sql("INSERT INTO experiment (scenario_id, idempotency_key, request_sha256, spec, total_runs) "
                        + "VALUES (?, ?, ?, CAST(? AS jsonb), ?) RETURNING id")
                .params(scenarioId, idempotencyKey, requestSha256, spec, totalRuns)
                .query(Long.class)
                .single();
    }

    public Optional<Row> find(long id) {
        return jdbc.sql(SELECT + "WHERE id = ?").param(id).query(Row.class).optional();
    }

    public Optional<Row> findByKey(String idempotencyKey) {
        return jdbc.sql(SELECT + "WHERE idempotency_key = ?").param(idempotencyKey).query(Row.class).optional();
    }

    public void addRun(long experimentId, long simRunId, long capMinor, BigDecimal contagionPerHour, long seed,
                       String currency) {
        jdbc.sql("INSERT INTO experiment_run "
                        + "(experiment_id, sim_run_id, cap_minor, contagion_per_hour, seed, currency) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")
                .params(experimentId, simRunId, capMinor, contagionPerHour, seed, currency)
                .update();
    }

    public void measured(long simRunId, long uninsuredMinor, long depositsMinor) {
        jdbc.sql("UPDATE experiment_run SET uninsured_minor = ?, deposits_minor = ? WHERE sim_run_id = ?")
                .params(uninsuredMinor, depositsMinor, simRunId)
                .update();
    }

    public List<CellTotals> totals(long experimentId) {
        return jdbc.sql("SELECT e.cap_minor, e.contagion_per_hour, "
                        + "count(*) FILTER (WHERE r.status = 'COMPLETED') AS completed, "
                        + "count(*) FILTER (WHERE r.outcome = 'SURVIVED') AS survived, "
                        + "sum(e.uninsured_minor) AS uninsured_minor, sum(e.deposits_minor) AS deposits_minor "
                        + "FROM experiment_run e JOIN sim_run r ON r.id = e.sim_run_id "
                        + "WHERE e.experiment_id = ? GROUP BY e.cap_minor, e.contagion_per_hour")
                .param(experimentId)
                .query(CellTotals.class)
                .list();
    }

    public void finish(long id, String status) {
        jdbc.sql("UPDATE experiment SET status = ?, finished_at = now() WHERE id = ? AND status = 'RUNNING'")
                .params(status, id)
                .update();
    }

    public int abortRunning() {
        return jdbc.sql("UPDATE experiment SET status = 'ABORTED', finished_at = now() WHERE status = 'RUNNING'")
                .update();
    }
}
