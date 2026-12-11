package com.bankrun.simulation.internal;

import com.bankrun.simulation.internal.persistence.ExperimentRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * A run cannot resume after a restart (its state was in memory), so unfinished runs become ABORTED. The ledger
 * stays correct because every tick is one transaction. Single node only.
 */
@Component
public class RunRecovery {

    private static final Logger log = LoggerFactory.getLogger(RunRecovery.class);

    private final SimRunRepository runs;

    private final ExperimentRepository experiments;

    RunRecovery(SimRunRepository runs, ExperimentRepository experiments) {
        this.runs = runs;
        this.experiments = experiments;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        experiments.abortRunning();
        int aborted = runs.abortPending();
        if (aborted > 0) {
            log.warn("Aborted {} unfinished simulation run(s) after restart", aborted);
        }
    }
}
