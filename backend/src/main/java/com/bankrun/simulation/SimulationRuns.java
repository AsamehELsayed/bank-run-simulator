package com.bankrun.simulation;

import java.util.Optional;

public interface SimulationRuns {

    Optional<RunView> find(long runId);
}
