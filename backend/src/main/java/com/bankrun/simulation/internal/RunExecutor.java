package com.bankrun.simulation.internal;

import com.bankrun.simulation.internal.engine.RunEngine;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Runs queued simulations in the background. The pool is a private field and not a bean on purpose: an
 * {@code Executor} bean would make Boot's application task executor back off.
 */
@Component
class RunExecutor {

    private static final Logger log = LoggerFactory.getLogger(RunExecutor.class);

    private final RunEngine engine;
    private final SimRunRepository runs;
    private final ExecutorService pool;

    RunExecutor(RunEngine engine, SimRunRepository runs,
                @Value("${bankrun.simulation.max-concurrent:2}") int maxConcurrent) {
        this.engine = engine;
        this.runs = runs;
        // 0 leaves every run QUEUED (used by tests)
        this.pool = maxConcurrent > 0 ? Executors.newFixedThreadPool(maxConcurrent) : null;
    }

    void submit(long runId) {
        if (pool == null) {
            return;
        }
        pool.execute(() -> {
            try {
                engine.execute(runId);
            } catch (Throwable e) {
                log.error("Simulation run {} died", runId, e);
                runs.markError(runId);
            }
        });
    }

    @PreDestroy
    void shutdown() {
        if (pool != null) {
            pool.shutdownNow();
        }
    }
}
