package com.bankrun.simulation;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.simulation.internal.engine.RunEngine;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import java.time.Duration;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** Opt-in ({@code -Dbankrun.perf=true}): 100,000 customers over 48 simulated hours in under 30 s. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@EnabledIfSystemProperty(named = "bankrun.perf", matches = "true")
class RunPerformanceTests {

	@Autowired
	private RunEngine engine;
	@Autowired
	private ScenarioRepository scenarios;
	@Autowired
	private SimRunRepository runRows;
	@Autowired
	private SimulationRuns runs;

	private long millis(String code) {
		long id = SimulationFixtures.queue(scenarios, runRows, code, 1L, 100_000, 48);
		long start = System.nanoTime();
		engine.execute(id);
		long millis = Duration.ofNanos(System.nanoTime() - start).toMillis();
		RunView run = runs.find(id).orElseThrow();
		System.out.println("M3_METRIC run_" + code + "_100k_ms=" + millis + " status=" + run.status()
				+ " outcome=" + run.outcome() + " simTime=" + run.simTime());
		return millis;
	}

	@Test
	void hundredThousandCustomersFinishInThirtySeconds() {
		SoftAssertions soft = new SoftAssertions();
		soft.assertThat(millis("RUMOR")).isLessThan(30_000L);
		soft.assertThat(millis("SVB_LIKE")).isLessThan(30_000L);
		soft.assertAll();
	}
}
