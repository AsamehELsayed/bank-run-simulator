package com.bankrun.simulation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.simulation.internal.RunRecovery;
import com.bankrun.simulation.internal.RunService;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** With no worker threads runs stay QUEUED, which makes recovery and the pending limit observable. */
@SpringBootTest(properties = {"bankrun.simulation.max-concurrent=0", "bankrun.simulation.max-pending=3"})
@Import(TestcontainersConfiguration.class)
class RunRecoveryTests {

	@Autowired
	private RunRecovery recovery;
	@Autowired
	private RunService runService;
	@Autowired
	private ScenarioRepository scenarios;
	@Autowired
	private SimRunRepository runs;

	private String status(long id) {
		return runs.find(id).orElseThrow().status();
	}

	@Test
	void unfinishedRunsBecomeAbortedAndThePendingLimitHolds() {
		long queued = SimulationFixtures.queue(scenarios, runs, "CALM", 1L, 100, 3);
		long running = SimulationFixtures.queue(scenarios, runs, "CALM", 2L, 100, 3);
		runs.markRunning(running);
		long scenarioId = runs.find(queued).orElseThrow().scenarioId();
		var request = new RunService.StartRun(null, 100, 3, null);
		long third = runService.start(scenarioId, UUID.randomUUID().toString(), request).run().id();

		assertThatThrownBy(() -> runService.start(scenarioId, UUID.randomUUID().toString(), request))
				.isInstanceOf(SimulationBusyException.class);

		recovery.recover();

		for (long id : new long[] {queued, running, third}) {
			assertThat(status(id)).isEqualTo("ABORTED");
			assertThat(runs.find(id).orElseThrow().errorCode()).isEqualTo("RESTART");
		}
	}
}
