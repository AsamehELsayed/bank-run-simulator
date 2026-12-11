package com.bankrun.simulation.internal;

import com.bankrun.simulation.RunOutcome;
import com.bankrun.simulation.RunStatus;
import com.bankrun.simulation.RunView;
import com.bankrun.simulation.SimulationRuns;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import com.bankrun.simulation.internal.persistence.SimRunRow;
import java.util.Optional;
import org.springframework.stereotype.Service;

@Service
class DefaultSimulationRuns implements SimulationRuns {

    private final SimRunRepository runs;

    DefaultSimulationRuns(SimRunRepository runs) {
        this.runs = runs;
    }

    @Override
    public Optional<RunView> find(long runId) {
        return runs.find(runId).map(DefaultSimulationRuns::view);
    }

    private static RunView view(SimRunRow r) {
        return new RunView(r.id(), r.scenarioId(), r.seed(), r.customerCount(), r.durationSimSeconds(),
                RunStatus.valueOf(r.status()), r.outcome() == null ? null : RunOutcome.valueOf(r.outcome()),
                r.failureReason(), r.failedAtSimTime(), r.bankId(), r.simTime(), r.snapshotCount(),
                r.resultSha256(), r.errorCode());
    }
}
