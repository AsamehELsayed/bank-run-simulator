package com.bankrun.metrics.internal;

import com.bankrun.simulation.RunSnapshotTaken;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class MetricSnapshotRepository {

    private static final String SELECT = "SELECT sim_run_id AS run_id, sim_time, bank_status, currency, "
            + "deposits_minor, insured_deposits_minor, uninsured_deposits_minor, cash_minor, hqla_l1_minor, "
            + "hqla_l2a_minor, loans_minor, cb_borrowing_minor, realized_losses_minor, equity_minor, "
            + "hqla_after_haircut_minor, lcr::text AS lcr, lcr_compliant, survival_horizon_hours, "
            + "outflow_share::text AS outflow_share, panic_share::text AS panic_share, outflow_minor_since_last, "
            + "withdrawals_settled_total, queue_len, gate_closed, "
            + "cb_facility_enabled AS central_bank_facility_enabled FROM metric_snapshot WHERE sim_run_id = ? ";

    private final JdbcClient jdbc;

    MetricSnapshotRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Redelivery of the same event is a no-op. */
    public void insertIfAbsent(RunSnapshotTaken s) {
        jdbc.sql("INSERT INTO metric_snapshot (sim_run_id, sim_time, bank_status, currency, deposits_minor, "
                        + "insured_deposits_minor, uninsured_deposits_minor, cash_minor, hqla_l1_minor, "
                        + "hqla_l2a_minor, loans_minor, cb_borrowing_minor, realized_losses_minor, equity_minor, "
                        + "hqla_after_haircut_minor, lcr, lcr_compliant, survival_horizon_hours, outflow_share, "
                        + "panic_share, outflow_minor_since_last, withdrawals_settled_total, queue_len, "
                        + "gate_closed, cb_facility_enabled) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (sim_run_id, sim_time) DO NOTHING")
                .params(s.runId(), s.simTime(), s.bankStatus(), s.currency(), s.depositsMinor(),
                        s.insuredDepositsMinor(), s.uninsuredDepositsMinor(), s.cashMinor(), s.hqlaL1Minor(),
                        s.hqlaL2aMinor(), s.loansMinor(), s.cbBorrowingMinor(), s.realizedLossesMinor(),
                        s.equityMinor(), s.hqlaAfterHaircutMinor(), decimal(s.lcr()), s.lcrCompliant(),
                        s.survivalHorizonHours(), decimal(s.outflowShare()), decimal(s.panicShare()),
                        s.outflowMinorSinceLast(), s.withdrawalsSettledTotal(), s.queueLen(), s.gateClosed(),
                        s.centralBankFacilityEnabled())
                .update();
    }

    private static BigDecimal decimal(String value) {
        return value == null ? null : new BigDecimal(value);
    }

    /** All snapshots of a run after a sim time (-1 for all), in time order. */
    public List<RunSnapshotTaken> after(long runId, long simTime) {
        return jdbc.sql(SELECT + "AND sim_time > ? ORDER BY sim_time").params(runId, simTime)
                .query(RunSnapshotTaken.class).list();
    }

    public int count(long runId) {
        return jdbc.sql("SELECT count(*) FROM metric_snapshot WHERE sim_run_id = ?").param(runId)
                .query(Integer.class).single();
    }
}
