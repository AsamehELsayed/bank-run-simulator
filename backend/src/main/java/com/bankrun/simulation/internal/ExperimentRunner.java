package com.bankrun.simulation.internal;

import com.bankrun.simulation.internal.engine.RunEngine;
import com.bankrun.simulation.internal.persistence.ExperimentRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Executes the runs of an experiment in parallel. Each run has its own bank and its own seeded streams, so the
 * results do not depend on the parallelism or on the order in which runs finish.
 */
@Component
class ExperimentRunner {

    /** One run to create and execute; the strings are those of {@link SimRunRepository#insertQueued}. */
    record Job(long capMinor, BigDecimal contagionPerHour, long seed, int customers, long durationSimSeconds,
               int tickSimSeconds, String params, String paramsSha256, String currency) {}

    private static final Logger log = LoggerFactory.getLogger(ExperimentRunner.class);

    private static final long RETRY_MILLIS = 5_000;

    private final RunEngine engine;
    private final SimRunRepository runs;
    private final ExperimentRepository experiments;
    private final ExecutorService pool;

    ExperimentRunner(RunEngine engine, SimRunRepository runs, ExperimentRepository experiments,
                     @Value("${bankrun.experiment.parallelism:4}") int parallelism) {
        this.engine = engine;
        this.runs = runs;
        this.experiments = experiments;
        this.pool = Executors.newFixedThreadPool(parallelism);
    }

    void submit(long experimentId, long scenarioId, List<Job> jobs) {
        AtomicInteger remaining = new AtomicInteger(jobs.size());
        AtomicBoolean failed = new AtomicBoolean();
        for (int n = 0; n < jobs.size(); n++) {
            Job job = jobs.get(n);
            // the space keeps these apart from client keys: the API only accepts 0x21-0x7E
            String key = "experiment " + experimentId + " " + n;
            pool.execute(() -> {
                try {
                    if (!execute(experimentId, scenarioId, key, job)) {
                        failed.set(true);
                    }
                } catch (Throwable e) {
                    log.error("Experiment {} run {} died", experimentId, key, e);
                    failed.set(true);
                } finally {
                    if (remaining.decrementAndGet() == 0) {
                        finish(experimentId, failed.get() ? "ERROR" : "COMPLETED");
                    }
                }
            });
        }
    }

    /** A RUNNING row blocks every later experiment, so this retries until the database takes the final status. */
    private void finish(long experimentId, String status) {
        while (true) {
            try {
                experiments.finish(experimentId, status);
                return;
            } catch (RuntimeException e) {
                log.error("Experiment {} could not be marked {}, retrying", experimentId, status, e);
                try {
                    Thread.sleep(RETRY_MILLIS);
                } catch (InterruptedException stopped) {
                    // shutting down: startup recovery will abort the row
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private boolean execute(long experimentId, long scenarioId, String key, Job job) {
        long runId = runs.insertQueued(scenarioId, key, job.paramsSha256(), job.seed(), job.customers(),
                job.durationSimSeconds(), job.tickSimSeconds(), job.params(), job.paramsSha256());
        try {
            experiments.addRun(experimentId, runId, job.capMinor(), job.contagionPerHour(), job.seed(),
                    job.currency());
            return engine.execute(runId).map(summary -> {
                experiments.measured(runId, summary.uninsuredMinor(), summary.depositsMinor());
                return true;
            }).orElse(false);
        } catch (Throwable e) {
            // a no-op if the run already finished
            runs.markError(runId);
            throw e;
        }
    }

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }
}
