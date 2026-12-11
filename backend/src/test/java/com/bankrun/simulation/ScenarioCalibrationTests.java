package com.bankrun.simulation;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.simulation.internal.engine.RunEngine;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import java.math.BigDecimal;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

/** The four built-in scenarios stay inside the bands of the milestone's definition of done (20,000 customers). */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@RecordApplicationEvents
class ScenarioCalibrationTests {

	private static final long DAY = 86_400L;

	@Autowired
	private RunEngine engine;
	@Autowired
	private ScenarioRepository scenarios;
	@Autowired
	private SimRunRepository runRows;
	@Autowired
	private SimulationRuns runs;
	@Autowired
	private ApplicationEvents events;

	/** Outflow share at the last snapshot not later than {@code simTime}. */
	private BigDecimal outflowAt(long runId, long simTime) {
		return events.stream(RunSnapshotTaken.class).filter(s -> s.runId() == runId && s.simTime() <= simTime)
				.reduce((a, b) -> b).map(s -> new BigDecimal(s.outflowShare())).orElseThrow();
	}

	private RunView run(String code, long seed) {
		long id = SimulationFixtures.run(engine, scenarios, runRows, code, seed, 20_000, 48);
		RunView run = runs.find(id).orElseThrow();
		System.out.println("M3_METRIC calib_" + code + "_seed" + seed + " outflow6=" + outflowAt(id, 6 * 3600)
				+ " outflow24=" + outflowAt(id, DAY) + " outflow48=" + outflowAt(id, 2 * DAY) + " outcome="
				+ run.outcome() + " failedAt=" + run.failedAtSimTime() + " reason=" + run.failureReason());
		return run;
	}

	@Test
	void scenariosStayInsideTheirBands() {
		SoftAssertions soft = new SoftAssertions();
		RunView calm = run("CALM", 1);
		soft.assertThat(calm.outcome()).isEqualTo(RunOutcome.SURVIVED);
		soft.assertThat(outflowAt(calm.runId(), 2 * DAY)).isLessThan(new BigDecimal("0.020000"));

		RunView rumor = run("RUMOR", 1);
		soft.assertThat(rumor.outcome()).isEqualTo(RunOutcome.SURVIVED);
		soft.assertThat(outflowAt(rumor.runId(), 2 * DAY)).isBetween(new BigDecimal("0.020000"),
				new BigDecimal("0.150000"));

		Long svbFailedAt = null;
		for (long seed = 1; seed <= 3; seed++) {
			RunView svb = run("SVB_LIKE", seed);
			soft.assertThat(outflowAt(svb.runId(), DAY)).isBetween(new BigDecimal("0.200000"),
					new BigDecimal("0.300000"));
			soft.assertThat(svb.outcome()).isEqualTo(RunOutcome.FAILED);
			soft.assertThat(svb.failedAtSimTime()).isBetween(DAY + 1, 2 * DAY - 1);
			if (seed == 1) {
				svbFailedAt = svb.failedAtSimTime();
			}
		}

		RunView digital = run("DIGITAL_RUN", 1);
		soft.assertThat(outflowAt(digital.runId(), 6 * 3600)).isGreaterThanOrEqualTo(new BigDecimal("0.250000"));
		soft.assertThat(digital.failedAtSimTime()).isNotNull();
		if (digital.failedAtSimTime() != null && svbFailedAt != null) {
			soft.assertThat(digital.failedAtSimTime()).isLessThan(svbFailedAt);
		}
		soft.assertAll();
	}
}
