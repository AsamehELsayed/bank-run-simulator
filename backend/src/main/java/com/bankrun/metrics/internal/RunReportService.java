package com.bankrun.metrics.internal;

import com.bankrun.simulation.RunSnapshotTaken;
import com.bankrun.simulation.RunStatus;
import com.bankrun.simulation.RunView;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;

@Service
public class RunReportService {

    private static final long DAY = 86_400L;

    private final MetricSnapshotRepository snapshots;

    RunReportService(MetricSnapshotRepository snapshots) {
        this.snapshots = snapshots;
    }

    /** Empty while the run is queued or running, or its last snapshots are not persisted yet. */
    public Optional<RunReport> report(RunView run) {
        if (run.status() == RunStatus.QUEUED || run.status() == RunStatus.RUNNING) {
            return Optional.empty();
        }
        List<RunSnapshotTaken> rows = snapshots.after(run.runId(), -1);
        if (run.status() == RunStatus.COMPLETED && rows.size() < run.snapshotCount()) {
            return Optional.empty();
        }
        RunSnapshotTaken first = rows.isEmpty() ? null : rows.getFirst();
        RunSnapshotTaken last = rows.isEmpty() ? null : rows.getLast();
        return Optional.of(new RunReport(run.runId(), run.scenarioId(), run.seed(), run.customers(),
                run.status().name(), run.outcome() == null ? null : run.outcome().name(), run.failureReason(),
                run.failedAtSimTime(),
                last == null ? null : last.currency(),
                first == null ? null : first.depositsMinor(),
                last == null ? null : last.depositsMinor(),
                rows.stream().mapToLong(RunSnapshotTaken::outflowMinorSinceLast).reduce(0L, Math::addExact),
                rows.stream().filter(s -> s.simTime() == DAY).map(RunSnapshotTaken::outflowShare).findFirst()
                        .orElse(null),
                last == null ? null : last.outflowShare(),
                rows.stream().map(RunSnapshotTaken::lcr).filter(v -> v != null).map(BigDecimal::new)
                        .min(BigDecimal::compareTo).map(BigDecimal::toPlainString).orElse(null),
                rows.stream().map(RunSnapshotTaken::survivalHorizonHours).min(Integer::compare).orElse(null),
                rows.stream().map(RunSnapshotTaken::queueLen).max(Integer::compare).orElse(null),
                rows.stream().map(s -> new BigDecimal(s.panicShare())).max(BigDecimal::compareTo)
                        .map(BigDecimal::toPlainString).orElse(null),
                last == null ? null : last.realizedLossesMinor(),
                last == null ? null : last.equityMinor(),
                last == null ? 0L : last.withdrawalsSettledTotal(),
                run.snapshotCount(), run.resultSha256()));
    }
}
